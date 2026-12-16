package opensuite.mcp;

import opensuite.core.HttpClient;
import opensuite.spider.Cdp.JsonValue;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * A connection as the page uses it: connect (handshake, the three lists, the review), call what is listed, and run the Origin check.
 * It holds what the server said so the page only shows it. Methods block while a request is out, so the page calls them off the event
 * thread.
 */
final class McpSession {

    private final McpClient client;
    private final Map<McpItem.Kind, List<McpItem>> items = new EnumMap<>(McpItem.Kind.class);
    private final List<McpReview.Finding> findings = new ArrayList<>();
    private final List<String> notes = new ArrayList<>();
    private ServerInfo info;
    private McpClient.Exchange originExchange;

    McpSession(String url, List<String> headerLines) { this(url, headerLines, null); }

    McpSession(String url, List<String> headerLines, HttpClient.Options options) {
        client = new McpClient(url, headerLines, options);
        for (McpItem.Kind k : McpItem.Kind.values()) items.put(k, List.of());
    }

    McpClient client() { return client; }

    synchronized ServerInfo info() { return info; }

    synchronized List<McpItem> items(McpItem.Kind kind) { return items.get(kind); }

    synchronized List<McpReview.Finding> findings() { return List.copyOf(findings); }

    /** The request of the last Origin check and what came back, as evidence for its finding; null before one. */
    synchronized McpClient.Exchange originExchange() { return originExchange; }

    /** What the server did not offer or refused, in words. */
    synchronized List<String> notes() { return List.copyOf(notes); }

    /**
     * The handshake and the three lists, then the review. A list the server does not have is noted and left empty; a handshake that fails,
     * or a failure to reach the server, is thrown.
     */
    void connect() throws McpException {
        ServerInfo got = client.initialize();
        Map<McpItem.Kind, List<McpItem>> listed = new EnumMap<>(McpItem.Kind.class);
        List<String> said = new ArrayList<>();
        for (McpItem.Kind kind : McpItem.Kind.values()) {
            try {
                listed.put(kind, client.list(kind));
            } catch (McpException e) {
                if (e.code() == 0 && e.getMessage().startsWith("the server could not be reached")) throw e;
                listed.put(kind, List.of());
                said.add("The " + kind.listField + " were not listed: " + e.getMessage());
            }
        }
        List<McpItem> all = new ArrayList<>();
        for (McpItem.Kind kind : McpItem.Kind.values()) all.addAll(listed.get(kind));
        List<McpReview.Finding> review = McpReview.review(facts(), all);
        synchronized (this) {
            info = got;
            items.putAll(listed);
            findings.clear();
            findings.addAll(review);
            notes.clear();
            notes.addAll(said);
        }
    }

    /** Call a tool, read a resource or get a prompt, as the item's kind says. {@code argsJson} is ignored for a resource. */
    String invoke(McpItem item, String argsJson) throws McpException {
        return switch (item.kind()) {
            case TOOL -> client.callTool(item.name(), argsJson);
            case RESOURCE -> client.readResource(item.detail());
            case PROMPT -> client.getPrompt(item.name(), argsJson);
        };
    }

    /** Send one request with a hostile Origin. Returns the finding when the server accepts it (and adds it to the findings), else null. */
    McpReview.Finding checkOrigin() throws McpException {
        McpClient.Exchange x = client.probe(List.of("Origin: http://evil.example"));
        int status = x.response() == null ? 0 : x.response().statusCode();
        String body = x.response() == null ? "" : new String(x.response().body(), java.nio.charset.StandardCharsets.UTF_8);
        McpReview.Finding f = McpReview.origin(status, body, facts());
        synchronized (this) {
            originExchange = x;
            if (f == null) notes.add("Origin check: the server refused or ignored a request from http://evil.example (HTTP " + status + ").");
            else findings.add(f);
        }
        return f;
    }

    private McpReview.Facts facts() {
        return new McpReview.Facts(client.service().secure() ? "https" + urlRest() : "http" + urlRest(), client.isLoopback(), client.sentCredentials());
    }

    private String urlRest() { return "://" + client.service().host() + ":" + client.service().port(); }

    /** Check that text is a JSON object before anything is sent; a convenience for the page. */
    static boolean isJsonObject(String text) {
        try { return JsonValue.parse(text).isObject(); } catch (RuntimeException e) { return false; }
    }
}
