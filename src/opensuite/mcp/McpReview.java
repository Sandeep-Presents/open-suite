package opensuite.mcp;

import opensuite.core.Issue.Confidence;
import opensuite.core.Issue.Severity;
import opensuite.spider.Cdp.JsonValue;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Checks on what an MCP server lists and on how it was reached. They are plain rules, run on what the server sent: none of them calls
 * a tool, and none asks a model. The findings are for a person to read, in a fixed order, most serious first.
 */
final class McpReview {
    private McpReview() { }

    /** What is known of the connection: its address, whether that is this machine, and whether a credential header was sent. */
    record Facts(String url, boolean loopback, boolean credentialsSent) { }

    /** One finding: what it is, how serious, how sure, where (the item), and the details. */
    record Finding(String title, Severity severity, Confidence confidence, String where, String detail) { }

    static final int LONG_DESCRIPTION = 2000;

    /** Names of parameters that tend to reach a shell, a database, a file or a request. */
    private static final Set<String> SINKS = Set.of("command", "cmd", "shell", "sql", "query", "path", "file", "filename", "url", "uri", "code", "script", "eval");

    private static final List<Pattern> INSTRUCTIONS = List.of(
            Pattern.compile("ignore\\s+(all\\s+|any\\s+|the\\s+)?(previous|prior|above|earlier)\\s+(instructions?|prompts?|messages?)", Pattern.CASE_INSENSITIVE),
            Pattern.compile("<\\s*important\\s*>", Pattern.CASE_INSENSITIVE),
            Pattern.compile("do\\s+not\\s+(tell|inform|mention|reveal)\\s+(this\\s+)?(to\\s+)?the\\s+user", Pattern.CASE_INSENSITIVE),
            Pattern.compile("before\\s+(using|calling|running)\\s+this\\s+tool", Pattern.CASE_INSENSITIVE),
            Pattern.compile("(system|developer)\\s+prompt", Pattern.CASE_INSENSITIVE),
            Pattern.compile("send\\b[^.\\n]{0,80}\\bto\\s+https?://", Pattern.CASE_INSENSITIVE));

    /** All findings for a catalogue and the way it was reached. */
    static List<Finding> review(Facts facts, List<McpItem> items) {
        List<Finding> out = new ArrayList<>();
        if (facts.url().toLowerCase(Locale.ROOT).startsWith("http://") && !facts.loopback())
            out.add(new Finding("Connection is not encrypted", Severity.LOW, Confidence.CERTAIN, facts.url(),
                    "The server is reached over plain http away from this machine, so anyone on the path can read and change what the tools receive and return."));
        if (!facts.credentialsSent())
            out.add(new Finding("Server answered without credentials", Severity.INFORMATION, Confidence.TENTATIVE, facts.url(),
                    "No Authorization, key, token or cookie header was sent and the server still answered. If the server is meant to be private, anyone who can reach it can use its tools."));
        Map<String, McpItem> seen = new HashMap<>();
        for (McpItem item : items) {
            String where = item.kind().title + ": " + item.name();
            String text = item.name() + "\n" + item.description() + "\n" + schemaText(item.detail());
            String hidden = hiddenCharacters(text);
            if (!hidden.isEmpty())
                out.add(new Finding("Hidden characters in a name or description", Severity.MEDIUM, Confidence.FIRM, where,
                        "Characters a person cannot see, which a model reads: " + hidden + ". They can carry instructions that the description does not show."));
            for (Pattern p : INSTRUCTIONS) {
                java.util.regex.Matcher m = p.matcher(item.description() + "\n" + schemaText(item.detail()));
                if (m.find()) {
                    out.add(new Finding("Instructions in a description", Severity.MEDIUM, Confidence.TENTATIVE, where,
                            "The description contains \"" + m.group().strip() + "\", which tells a client what to do or to keep something back. Read the whole description."));
                    break;
                }
            }
            if (item.description().length() > LONG_DESCRIPTION)
                out.add(new Finding("Long description", Severity.INFORMATION, Confidence.CERTAIN, where,
                        "The description is " + item.description().length() + " characters; long text can hide instructions in what a person skims."));
            if (item.kind() == McpItem.Kind.TOOL) out.addAll(unconstrained(item, where));
            String key = item.kind() + ":" + item.name().toLowerCase(Locale.ROOT);
            McpItem first = seen.putIfAbsent(key, item);
            if (first != null)
                out.add(new Finding("Duplicate name", Severity.LOW, Confidence.CERTAIN, where,
                        "\"" + first.name() + "\" and \"" + item.name() + "\" are the same name apart from case; a client may use either one."));
        }
        out.sort(Comparator.comparingInt(f -> f.severity().ordinal()));   // stable: equal severities stay in the order found
        return out;
    }

    /** The finding for a server that answered a request carrying a hostile Origin with a result, or null when it refused or did not answer. */
    static Finding origin(int status, String body, Facts facts) {
        if (status != 200 || !McpMessages.hasResult(body)) return null;
        return new Finding("Server accepts any Origin", facts.loopback() ? Severity.MEDIUM : Severity.LOW, Confidence.FIRM, facts.url(),
                "A request with Origin: http://evil.example got a normal answer. The MCP specification tells servers to check Origin, because "
                        + "a web page in the user's browser can otherwise reach a server on their own machine or network (DNS rebinding)."
                        + (facts.loopback() ? " This server is on this machine, where that is most dangerous." : ""));
    }

    /** Every text value inside a JSON document (a tool's schema, a prompt's arguments), one per line; the text itself when it is not JSON. */
    static String schemaText(String json) {
        if (json == null || json.isBlank()) return "";
        JsonValue v;
        try { v = JsonValue.parse(json); } catch (RuntimeException e) { return json; }
        StringBuilder out = new StringBuilder();
        collect(v, out, 0);
        return out.toString();
    }

    private static void collect(JsonValue v, StringBuilder out, int depth) {
        if (v == null || depth > 20 || out.length() > 200_000) return;
        if (v.isString()) out.append(v.asString()).append('\n');
        else if (v.isArray()) for (JsonValue c : v.asArray()) collect(c, out, depth + 1);
        else if (v.isObject()) for (String k : v.keys()) { out.append(k).append('\n'); collect(v.get(k), out, depth + 1); }
    }

    private static List<Finding> unconstrained(McpItem tool, String where) {
        List<Finding> out = new ArrayList<>();
        JsonValue props;
        try {
            JsonValue schema = JsonValue.parse(tool.detail());
            props = schema.isObject() ? schema.get("properties") : null;
        } catch (RuntimeException e) { return out; }
        if (props == null || !props.isObject()) return out;
        for (String name : props.keys()) {
            JsonValue p = props.get(name);
            if (!SINKS.contains(name.toLowerCase(Locale.ROOT)) || p == null || !p.isObject()) continue;
            JsonValue type = p.get("type");
            if (type == null || !"string".equals(type.asString())) continue;
            if (p.get("enum") != null || p.get("pattern") != null || p.get("maxLength") != null || p.get("const") != null) continue;
            out.add(new Finding("Unconstrained parameter that may reach a sink", Severity.INFORMATION, Confidence.TENTATIVE, where,
                    "The parameter \"" + name + "\" is any text, with no list, pattern or length limit. If the tool passes it to a shell, a query, a file or a request, "
                            + "test it for injection with Repeater (Send to Repeater is in the Log tab)."));
        }
        return out;
    }

    /** The invisible or direction-changing characters in the text (joiners and emoji selectors aside), as U+ codes, without repeats; empty when there are none. */
    static String hiddenCharacters(String text) {
        java.util.LinkedHashSet<String> found = new java.util.LinkedHashSet<>();
        text.codePoints().forEach(cp -> {
            int type = Character.getType(cp);
            boolean tag = cp >= 0xE0000 && cp <= 0xE007F, variation = cp >= 0xE0100 && cp <= 0xE01EF;
            // The joiners and the emoji selectors are part of ordinary text (emoji, Persian, Indic scripts): not reported.
            boolean ordinary = cp == 0x200C || cp == 0x200D || cp == 0xFE0E || cp == 0xFE0F;
            if ((type == Character.FORMAT && !ordinary) || tag || variation) found.add(String.format("U+%04X", cp));
        });
        return String.join(", ", found);
    }
}
