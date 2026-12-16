package opensuite.mcp;

import opensuite.spider.Cdp;
import opensuite.spider.Cdp.JsonValue;

import java.util.ArrayList;
import java.util.List;

/** The JSON-RPC 2.0 messages of the Model Context Protocol: writing a request, and finding the reply to one in what a server sent back. */
final class McpMessages {
    private McpMessages() { }

    /** {@code text} as a JSON string, quotes included. */
    static String quote(String text) { return "\"" + Cdp.jsonEscape(text) + "\""; }

    /** A request; {@code paramsJson} is JSON text, or null for none. */
    static String request(long id, String method, String paramsJson) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":" + quote(method)
                + (paramsJson == null ? "" : ",\"params\":" + paramsJson) + "}";
    }

    /** A notification: a message that expects no reply. */
    static String notification(String method) {
        return "{\"jsonrpc\":\"2.0\",\"method\":" + quote(method) + "}";
    }

    /**
     * The data of each event in an event stream, in order. The lines of one event's data are joined with a line feed; a line that is not
     * data (an event name, an id, a comment) is dropped.
     */
    static List<String> events(String body) {
        List<String> out = new ArrayList<>();
        StringBuilder data = new StringBuilder();
        boolean any = false;
        for (String line : body.split("\r\n|\n|\r", -1)) {
            if (line.isEmpty()) {
                if (any) out.add(data.toString());
                data.setLength(0);
                any = false;
            } else if (line.startsWith("data:")) {
                String v = line.substring(5);
                if (v.startsWith(" ")) v = v.substring(1);
                if (any) data.append('\n');
                data.append(v);
                any = true;
            }
        }
        if (any) out.add(data.toString());
        return out;
    }

    /**
     * The result of the reply to request {@code id}, from a JSON body or an event stream.
     *
     * @throws McpException the server answered with an error, or what it sent is not the reply
     */
    static JsonValue result(long id, String contentType, String body) throws McpException {
        if (body == null || body.isBlank()) throw new McpException("the reply was empty");
        boolean stream = contentType != null && contentType.toLowerCase(java.util.Locale.ROOT).contains("text/event-stream");
        JsonValue found = null;
        for (String text : stream ? events(body) : List.of(body)) {
            JsonValue v;
            try { v = JsonValue.parse(text); } catch (RuntimeException e) { continue; }
            JsonValue hit = replyIn(v, id);
            if (hit != null) { found = hit; break; }
            if (!stream) {
                JsonValue got = v.isObject() ? v.get("id") : null;
                boolean other = got != null && !(got.isNumber() && got.asLong() == id);
                throw new McpException(other ? "the reply is for another request, not this one" : "the reply has neither a result nor an error");
            }
        }
        if (found == null) throw new McpException(stream ? "the event stream had no reply to this request" : "the reply is not JSON");
        JsonValue error = found.get("error");
        if (error != null && error.isObject()) {
            JsonValue message = error.get("message"), code = error.get("code");
            throw new McpException(code == null ? 0 : code.asInt(), "the server reported an error"
                    + (code == null ? "" : " " + code.asInt()) + ": " + (message == null ? "(no message)" : message.asString()));
        }
        JsonValue result = found.get("result");
        if (result == null) throw new McpException("the reply has neither a result nor an error");
        return result;
    }

    /** Whether a body (a JSON message or batch, or an event stream of them) holds a result and no error, whatever its id. */
    static boolean hasResult(String body) {
        if (body == null) return false;
        List<String> texts = new ArrayList<>(List.of(body));
        texts.addAll(events(body));
        for (String t : texts) {
            JsonValue v;
            try { v = JsonValue.parse(t); } catch (RuntimeException e) { continue; }
            List<JsonValue> messages = v.isArray() ? v.asArray() : List.of(v);
            for (JsonValue m : messages)
                if (m.isObject() && m.get("result") != null && m.get("error") == null) return true;
        }
        return false;
    }

    /** The message with this id, from a message or a batch of them; null when none has it. */
    private static JsonValue replyIn(JsonValue v, long id) {
        if (v.isArray()) {
            for (JsonValue m : v.asArray()) {
                JsonValue hit = replyIn(m, id);
                if (hit != null) return hit;
            }
            return null;
        }
        if (!v.isObject()) return null;
        JsonValue got = v.get("id");
        if (got == null || !got.isNumber() || got.asLong() != id) return null;
        return v.get("result") == null && v.get("error") == null ? null : v;
    }
}
