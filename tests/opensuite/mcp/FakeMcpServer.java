package opensuite.mcp;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A scripted MCP server on the loopback address, for the tests: every request is kept, and a function says how to answer it. */
final class FakeMcpServer implements AutoCloseable {

    record Req(String method, Map<String, String> headers, String body) {
        /** The JSON-RPC method in the body, or "". */
        String rpc() { return find("\"method\"\\s*:\\s*\"([^\"]*)\""); }
        /** The JSON-RPC id in the body, or "null". */
        String id() { return find("\"id\"\\s*:\\s*(\\d+)"); }
        private String find(String regex) {
            Matcher m = Pattern.compile(regex).matcher(body);
            return m.find() ? m.group(1) : (regex.contains("id") ? "null" : "");
        }
    }

    record Reply(int status, String type, String body, Map<String, String> headers) {
        static Reply json(String body) { return new Reply(200, "application/json", body, Map.of()); }
        static Reply sse(String... dataLines) {
            StringBuilder b = new StringBuilder();
            for (String d : dataLines) b.append("event: message\ndata: ").append(d).append("\n\n");
            return new Reply(200, "text/event-stream", b.toString(), Map.of());
        }
        static Reply status(int code) { return new Reply(code, "text/plain", "", Map.of()); }
        Reply with(String name, String value) {
            Map<String, String> h = new LinkedHashMap<>(headers);
            h.put(name, value);
            return new Reply(status, type, body, h);
        }
    }

    final List<Req> seen = new CopyOnWriteArrayList<>();
    volatile Function<Req, Reply> script = r -> Reply.status(404);
    private final HttpServer server;

    FakeMcpServer() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) { throw new RuntimeException(e); }
        server.createContext("/mcp", ex -> {
            Map<String, String> h = new LinkedHashMap<>();
            ex.getRequestHeaders().forEach((k, v) -> h.put(k.toLowerCase(Locale.ROOT), String.join(", ", v)));
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Req req = new Req(ex.getRequestMethod(), h, body);
            seen.add(req);
            Reply r = script.apply(req);
            byte[] out = r.body().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", r.type());
            r.headers().forEach((k, v) -> ex.getResponseHeaders().set(k, v));
            ex.sendResponseHeaders(r.status(), out.length == 0 ? -1 : out.length);
            if (out.length > 0) ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
    }

    String url() { return "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp"; }

    int port() { return server.getAddress().getPort(); }

    @Override public void close() { server.stop(0); }

    /** The answer a well-behaved server gives: a handshake with a session id, three catalogues, and echoes for the calls. */
    static Function<Req, Reply> wellBehaved() {
        return r -> {
            String id = r.id();
            return switch (r.rpc()) {
                case "initialize" -> Reply.json("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"protocolVersion\":\"2025-06-18\","
                        + "\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"demo\",\"version\":\"1.2\"}}}").with("Mcp-Session-Id", "sess-1");
                case "notifications/initialized" -> Reply.status(202);
                case "tools/list" -> Reply.json("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"tools\":["
                        + "{\"name\":\"echo\",\"description\":\"Repeats the text\",\"inputSchema\":{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\",\"maxLength\":50}}}}]}}");
                case "resources/list" -> Reply.json("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"resources\":["
                        + "{\"uri\":\"file:///notes.txt\",\"name\":\"notes\",\"description\":\"Notes\"}]}}");
                case "prompts/list" -> Reply.json("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"prompts\":["
                        + "{\"name\":\"greet\",\"description\":\"Greets\",\"arguments\":[{\"name\":\"who\",\"required\":true}]}]}}");
                case "tools/call" -> Reply.json("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"hi\"}]}}");
                case "resources/read" -> Reply.json("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"contents\":[{\"uri\":\"file:///notes.txt\",\"text\":\"n\"}]}}");
                case "prompts/get" -> Reply.json("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"messages\":[]}}");
                default -> Reply.json("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}");
            };
        };
    }
}
