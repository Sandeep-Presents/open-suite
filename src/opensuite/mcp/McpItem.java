package opensuite.mcp;

import opensuite.spider.Cdp.JsonValue;

import java.util.ArrayList;
import java.util.List;

/**
 * One thing a server offers: a tool, a resource or a prompt.
 *
 * @param detail the tool's input schema, the resource's address, or the prompt's arguments, as JSON text
 * @param raw    the item exactly as the server listed it
 */
record McpItem(Kind kind, String name, String description, String detail, String raw) {

    enum Kind {
        TOOL("tools/list", "tools", "Tools"), RESOURCE("resources/list", "resources", "Resources"), PROMPT("prompts/list", "prompts", "Prompts");

        final String listMethod, listField, title;

        Kind(String listMethod, String listField, String title) {
            this.listMethod = listMethod;
            this.listField = listField;
            this.title = title;
        }

        @Override public String toString() { return title; }
    }

    /** The items in a list reply's result; entries that are not objects are skipped. */
    static List<McpItem> from(Kind kind, JsonValue result) {
        List<McpItem> out = new ArrayList<>();
        JsonValue list = result == null ? null : result.get(kind.listField);
        if (list == null || !list.isArray()) return out;
        for (JsonValue v : list.asArray()) {
            if (!v.isObject()) continue;
            String name = text(v, "name"), description = text(v, "description");
            String detail = switch (kind) {
                case TOOL -> raw(v, "inputSchema");
                case RESOURCE -> text(v, "uri");
                case PROMPT -> raw(v, "arguments");
            };
            if (name.isEmpty() && kind == Kind.RESOURCE) name = detail;
            if (name.isEmpty()) continue;   // nothing to call or read it by
            out.add(new McpItem(kind, name, description, detail, v.raw()));
        }
        return out;
    }

    private static String text(JsonValue v, String key) {
        JsonValue c = v.get(key);
        String s = c == null ? null : c.asString();
        return s == null ? "" : s;
    }

    private static String raw(JsonValue v, String key) {
        JsonValue c = v.get(key);
        return c == null ? "" : c.raw();
    }
}
