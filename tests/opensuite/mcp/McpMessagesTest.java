package opensuite.mcp;

import opensuite.spider.Cdp.JsonValue;
import opensuite.testkit.Expect;
import opensuite.testkit.Harness;

import java.util.List;

/** The JSON-RPC messages an MCP client writes, and how a reply for one request is found in a JSON body or an event stream. */
public final class McpMessagesTest {

    private static McpException refused(Runnable0 r) {
        try { r.run(); return null; } catch (McpException e) { return e; }
    }

    private static JsonValue res(long id, String type, String body) {
        try { return McpMessages.result(id, type, body); } catch (McpException e) { throw new RuntimeException(e); }
    }

    private interface Runnable0 { void run() throws McpException; }

    public void run() {
        Harness.suite("mcp messages");

        Harness.test("a request carries its id, method and params, and a notification has no id", () -> {
            String r = McpMessages.request(7, "tools/call", "{\"name\":\"echo\"}");
            JsonValue v = JsonValue.parse(r);
            Expect.equal(v.get("jsonrpc").asString(), "2.0", "version");
            Expect.equal(v.get("id").asInt(), 7, "id");
            Expect.equal(v.get("method").asString(), "tools/call", "method");
            Expect.equal(v.get("params").get("name").asString(), "echo", "params");
            Expect.isTrue(JsonValue.parse(McpMessages.request(1, "tools/list", null)).get("params") == null, "no params when none");
            JsonValue n = JsonValue.parse(McpMessages.notification("notifications/initialized"));
            Expect.isTrue(n.get("id") == null && n.get("method").asString().equals("notifications/initialized"), "notification");
        });

        Harness.test("a JSON reply gives its result; an error reply says its code and message", () -> {
            JsonValue ok = res(3, "application/json; charset=utf-8", "{\"jsonrpc\":\"2.0\",\"id\":3,\"result\":{\"a\":1}}");
            Expect.equal(ok.get("a").asInt(), 1, "result");
            McpException e = refused(() -> McpMessages.result(3, "application/json", "{\"jsonrpc\":\"2.0\",\"id\":3,\"error\":{\"code\":-32602,\"message\":\"bad arguments\"}}"));
            Expect.isTrue(e != null && e.code() == -32602 && e.getMessage().contains("bad arguments"), "error");
        });

        Harness.test("an event stream gives the reply for the id among other events", () -> {
            String body = "event: message\ndata: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{}}\n\n"
                    + "event: message\ndata: {\"jsonrpc\":\"2.0\",\"id\":9,\"result\":{\"ok\":true}}\n\n";
            Expect.isTrue(res(9, "text/event-stream", body).get("ok").asBoolean(), "found");
            Expect.equal(McpMessages.events("data: a\r\ndata: b\r\n\r\ndata: c\n\n"), List.of("a\nb", "c"), "multi-line data and CRLF");
        });

        Harness.test("a body that is not the reply says what is wrong", () -> {
            Expect.isTrue(refused(() -> McpMessages.result(1, "application/json", "<html>")).getMessage().contains("not JSON"), "not JSON");
            Expect.isTrue(refused(() -> McpMessages.result(1, "application/json", "{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{}}")).getMessage().contains("another request"), "other id");
            Expect.isTrue(refused(() -> McpMessages.result(1, "text/event-stream", "data: {\"id\":5,\"result\":{}}\n\n")).getMessage().contains("no reply"), "no reply in the stream");
            Expect.isTrue(refused(() -> McpMessages.result(1, "application/json", "")).getMessage().contains("empty"), "empty");
            Expect.isTrue(refused(() -> McpMessages.result(1, "application/json", "{\"jsonrpc\":\"2.0\",\"id\":1}")).getMessage().contains("neither"), "neither result nor error");
            Expect.isTrue(refused(() -> McpMessages.result(1, "application/json", "[1,2")).getMessage().contains("not JSON"), "cut off");
        });

        Harness.test("text goes into a JSON string safely", () -> {
            String r = McpMessages.request(1, "x", "{\"t\":" + McpMessages.quote("a\"b\\c\n\u0001é") + "}");
            Expect.equal(JsonValue.parse(r).get("params").get("t").asString(), "a\"b\\c\n\u0001é", "round trip");
        });
    }
}
