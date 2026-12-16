package opensuite.mcp;

import opensuite.mcp.FakeMcpServer.Reply;
import opensuite.mcp.FakeMcpServer.Req;
import opensuite.testkit.Expect;
import opensuite.testkit.Harness;

import java.util.List;

/** The MCP client against a scripted loopback server: the handshake, the lists, the calls, and what goes wrong. */
public final class McpClientTest {

    private static McpException refused(Thrower t) {
        try { t.run(); return null; } catch (McpException e) { return e; }
    }

    private interface Thrower { void run() throws McpException; }

    private static void with(java.util.function.Consumer<FakeMcpServer> body) {
        try (FakeMcpServer s = new FakeMcpServer()) {
            s.script = FakeMcpServer.wellBehaved();
            body.accept(s);
        }
    }

    public void run() {
        Harness.suite("mcp client");

        Harness.test("initialize asks for the protocol, tells the server it is ready, and keeps the session id", () -> with(s -> {
            McpClient c = new McpClient(s.url(), List.of());
            ServerInfo info;
            try { info = c.initialize(); } catch (McpException e) { throw new RuntimeException(e); }
            Expect.equal(info.name(), "demo", "server name");
            Expect.equal(info.version(), "1.2", "server version");
            Expect.equal(info.protocolVersion(), "2025-06-18", "protocol");
            Expect.equal(info.sessionId(), "sess-1", "session id");
            Expect.equal(s.seen.size(), 2, "initialize, then the notification");
            Expect.equal(s.seen.get(0).rpc(), "initialize", "first");
            Expect.equal(s.seen.get(1).rpc(), "notifications/initialized", "second");
            Expect.isTrue(s.seen.get(0).headers().get("accept").contains("text/event-stream")
                    && s.seen.get(0).headers().get("accept").contains("application/json"), "accepts both reply kinds");
            Expect.equal(s.seen.get(1).headers().get("mcp-session-id"), "sess-1", "the session id comes back");
            Expect.equal(s.seen.get(1).headers().get("mcp-protocol-version"), "2025-06-18", "the protocol version is named");
            Expect.isTrue(s.seen.get(0).headers().get("mcp-session-id") == null, "none before there is one");
        }));

        Harness.test("the three lists come back, and a call, a read and a get carry their arguments", () -> with(s -> {
            try {
                McpClient c = new McpClient(s.url(), List.of());
                c.initialize();
                List<McpItem> tools = c.list(McpItem.Kind.TOOL);
                Expect.equal(tools.size(), 1, "one tool");
                Expect.equal(tools.get(0).name(), "echo", "its name");
                Expect.equal(tools.get(0).description(), "Repeats the text", "its description");
                Expect.isTrue(tools.get(0).detail().contains("maxLength"), "its schema");
                Expect.equal(c.list(McpItem.Kind.RESOURCE).get(0).detail(), "file:///notes.txt", "a resource's address");
                Expect.isTrue(c.list(McpItem.Kind.PROMPT).get(0).detail().contains("who"), "a prompt's arguments");
                Expect.isTrue(c.callTool("echo", "{\"text\":\"a\\\"b\"}").contains("\"hi\""), "the call's result");
                Req call = s.seen.stream().filter(r -> r.rpc().equals("tools/call")).findFirst().orElseThrow();
                Expect.isTrue(call.body().contains("\"name\":\"echo\"") && call.body().contains("\"arguments\":{\"text\":\"a\\\"b\"}"), call.body());
                Expect.isTrue(c.readResource("file:///notes.txt").contains("\"n\""), "read");
                Expect.isTrue(s.seen.stream().anyMatch(r -> r.rpc().equals("resources/read") && r.body().contains("\"uri\":\"file:///notes.txt\"")), "uri sent");
                c.getPrompt("greet", "{\"who\":\"x\"}");
                Expect.isTrue(s.seen.stream().anyMatch(r -> r.rpc().equals("prompts/get") && r.body().contains("\"arguments\":{\"who\":\"x\"}")), "prompt arguments");
                Expect.equal(c.exchanges().size(), 8, "every request is kept, the notification included");
                Expect.isTrue(c.exchanges().get(2).response() != null && c.exchanges().get(2).request() != null, "request and response kept");
            } catch (McpException e) { throw new RuntimeException(e); }
        }));

        Harness.test("a list that continues with a cursor is followed, up to a limit", () -> with(s -> {
            s.script = r -> {
                if (!r.rpc().equals("tools/list")) return FakeMcpServer.wellBehaved().apply(r);
                boolean first = !r.body().contains("cursor");
                return Reply.json("{\"jsonrpc\":\"2.0\",\"id\":" + r.id() + ",\"result\":{\"tools\":[{\"name\":\"t" + s.seen.size() + "\"}],\"nextCursor\":\"c" + s.seen.size() + "\"}}");
            };
            try {
                McpClient c = new McpClient(s.url(), List.of());
                c.initialize();
                List<McpItem> all = c.list(McpItem.Kind.TOOL);
                Expect.equal(all.size(), McpClient.MOST_PAGES, "stops at the page limit when the server never ends");
            } catch (McpException e) { throw new RuntimeException(e); }
        }));

        Harness.test("a reply sent as an event stream is read", () -> with(s -> {
            s.script = r -> r.rpc().equals("tools/call")
                    ? Reply.sse("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/message\",\"params\":{}}",
                                "{\"jsonrpc\":\"2.0\",\"id\":" + r.id() + ",\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"streamed\"}]}}")
                    : FakeMcpServer.wellBehaved().apply(r);
            try {
                McpClient c = new McpClient(s.url(), List.of());
                c.initialize();
                Expect.isTrue(c.callTool("echo", "{}").contains("streamed"), "streamed result");
            } catch (McpException e) { throw new RuntimeException(e); }
        }));

        Harness.test("what goes wrong is said: JSON-RPC errors, HTTP errors, an unreachable server, and a wrong reply", () -> with(s -> {
            try {
                McpClient c = new McpClient(s.url(), List.of());
                c.initialize();
                McpException unknown = refused(() -> c.callTool("echo", "{}") /* works */);
                Expect.isTrue(unknown == null, "control: a call works");
                s.script = r -> r.rpc().equals("tools/call")
                        ? Reply.json("{\"jsonrpc\":\"2.0\",\"id\":" + r.id() + ",\"error\":{\"code\":-32602,\"message\":\"Unknown tool\"}}")
                        : FakeMcpServer.wellBehaved().apply(r);
                McpException e1 = refused(() -> c.callTool("nope", "{}"));
                Expect.isTrue(e1 != null && e1.code() == -32602 && e1.getMessage().contains("Unknown tool"), "JSON-RPC error");
                s.script = r -> Reply.status(401);
                McpException e2 = refused(() -> c.list(McpItem.Kind.TOOL));
                Expect.isTrue(e2 != null && e2.getMessage().contains("401"), "HTTP status");
                s.script = r -> new Reply(500, "text/html", "<h1>oops</h1>", java.util.Map.of());
                McpException e3 = refused(() -> c.list(McpItem.Kind.TOOL));
                Expect.isTrue(e3 != null && e3.getMessage().contains("500"), "server error");
                s.script = r -> Reply.json("{\"jsonrpc\":\"2.0\",\"id\":999,\"result\":{}}");
                McpException e4 = refused(() -> c.list(McpItem.Kind.TOOL));
                Expect.isTrue(e4 != null && e4.getMessage().contains("another request"), "wrong id");
            } catch (McpException e) { throw new RuntimeException(e); }
            McpException dead = refused(() -> new McpClient("http://127.0.0.1:1/mcp", List.of()).initialize());
            Expect.isTrue(dead != null && dead.getMessage().length() > 5, "unreachable");
        }));

        Harness.test("the headers typed by the person go on every request, and the client's own cannot be replaced", () -> with(s -> {
            try {
                McpClient c = new McpClient(s.url(), List.of("Authorization: Bearer abc", "X-Api-Key:  k1 "));
                c.initialize();
                c.list(McpItem.Kind.TOOL);
                for (Req r : s.seen) {
                    Expect.equal(r.headers().get("authorization"), "Bearer abc", "authorization on " + r.rpc());
                    Expect.equal(r.headers().get("x-api-key"), "k1", "value trimmed");
                }
                Expect.isTrue(c.sentCredentials(), "credentials were sent");
                Expect.isTrue(!new McpClient(s.url(), List.of()).sentCredentials(), "none typed");
            } catch (McpException e) { throw new RuntimeException(e); }
            for (String bad : new String[]{"Content-Type: text/plain", "accept: */*", "Host: evil", "Content-Length: 5", "Mcp-Session-Id: x", "no colon here", ": novalue"}) {
                boolean refusedLine = false;
                try { new McpClient(s.url(), List.of(bad)); } catch (IllegalArgumentException e) { refusedLine = true; }
                Expect.isTrue(refusedLine, "refused: " + bad);
            }
        }));

        Harness.test("only http and https addresses are accepted", () -> {
            for (String bad : new String[]{"", "ftp://a.test/x", "file:///etc/passwd", "a.test/mcp", "http://", "javascript:alert(1)"}) {
                boolean refusedUrl = false;
                try { new McpClient(bad, List.of()); } catch (IllegalArgumentException e) { refusedUrl = true; }
                Expect.isTrue(refusedUrl, "refused: " + bad);
            }
            Expect.equal(new McpClient("https://a.test/mcp", List.of()).service().port(), 443, "https default port");
            Expect.isTrue(new McpClient("http://127.0.0.1:81/mcp", List.of()).isLoopback(), "loopback");
            Expect.isTrue(!new McpClient("http://a.test/mcp", List.of()).isLoopback(), "not loopback");
        });

        Harness.test("probe sends one request with the chosen headers and keeps it apart from the session", () -> with(s -> {
            try {
                McpClient c = new McpClient(s.url(), List.of());
                c.initialize();
                s.seen.clear();
                McpClient.Exchange x = c.probe(List.of("Origin: http://evil.example"));
                Expect.equal(s.seen.size(), 1, "one request");
                Expect.equal(s.seen.get(0).headers().get("origin"), "http://evil.example", "the origin was sent");
                Expect.isTrue(s.seen.get(0).headers().get("mcp-session-id") == null, "no session id");
                Expect.equal(x.response().statusCode(), 200, "the exchange is returned");
                Expect.isTrue(c.exchanges().contains(x), "and logged");
            } catch (McpException e) { throw new RuntimeException(e); }
        }));

        Harness.test("arguments with anything after the JSON object are refused, not sent", () -> with(s -> {
            try {
                McpClient c = new McpClient(s.url(), List.of());
                c.initialize();
                for (String bad : new String[]{"{} , \"name\":\"other\"", "{\"a\":1}} garbage", "[1]", "\"text\"", "{\"a\":1} {\"b\":2}"}) {
                    McpException e = refused(() -> c.callTool("echo", bad));
                    Expect.isTrue(e != null && e.getMessage().contains("JSON"), "refused: " + bad);
                }
                Expect.equal(s.seen.stream().filter(r -> r.rpc().equals("tools/call")).count(), 0L, "none sent");
                Expect.isTrue(c.callTool("echo", "  {\"a\": 1}  \n").contains("hi"), "spaces around a good object are fine");
            } catch (McpException e) { throw new RuntimeException(e); }
        }));

        Harness.test("a host that only starts with 127. is not this machine, and the loopback forms are", () -> {
            for (String no : new String[]{"http://127.evil.com/mcp", "http://127.0.0.1.evil.com/mcp", "http://a.test/mcp"})
                Expect.isTrue(!new McpClient(no, List.of()).isLoopback(), no);
            for (String yes : new String[]{"http://127.0.0.1/mcp", "http://127.5.6.7:8/mcp", "http://localhost:3000/mcp", "http://[::1]:3000/mcp", "http://LOCALHOST/mcp"})
                Expect.isTrue(new McpClient(yes, List.of()).isLoopback(), yes);
        });

        Harness.test("credentials written into the address are refused, with where to put them", () -> {
            boolean refusedUrl = false;
            try { new McpClient("http://user:pw@a.test/mcp", List.of()); }
            catch (IllegalArgumentException e) { refusedUrl = e.getMessage().contains("header"); }
            Expect.isTrue(refusedUrl, "userinfo");
        });

        Harness.test("a cursor that comes round again ends the list, and items with no name are left out", () -> with(s -> {
            s.script = r -> {
                if (!r.rpc().equals("tools/list")) return FakeMcpServer.wellBehaved().apply(r);
                boolean second = r.body().contains("\"cursor\":\"B\"");
                return Reply.json("{\"jsonrpc\":\"2.0\",\"id\":" + r.id() + ",\"result\":{\"tools\":[{\"name\":\"" + (second ? "two" : "one") + "\"},{\"description\":\"no name\"},5],\"nextCursor\":\"" + (second ? "A" : "B") + "\"}}");
            };
            try {
                McpClient c = new McpClient(s.url(), List.of());
                c.initialize();
                List<McpItem> all = c.list(McpItem.Kind.TOOL);
                Expect.equal(all.size(), 3, "one, two, then the page after A repeats B: the list ends there, not after 20 pages");
                Expect.equal(all.get(0).name() + all.get(1).name() + all.get(2).name(), "onetwoone", "the nameless one and the number are skipped");
            } catch (McpException e) { throw new RuntimeException(e); }
        }));

        Harness.test("a session the server has dropped (404) says to connect again", () -> with(s -> {
            try {
                McpClient c = new McpClient(s.url(), List.of());
                c.initialize();
                s.script = r -> Reply.status(404);
                McpException e = refused(() -> c.list(McpItem.Kind.TOOL));
                Expect.isTrue(e != null && e.getMessage().contains("404") && e.getMessage().contains("connect again"), e == null ? "none" : e.getMessage());
            } catch (McpException e) { throw new RuntimeException(e); }
        }));
    }
}
