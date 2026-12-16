package opensuite.mcp;

import opensuite.mcp.FakeMcpServer.Reply;
import opensuite.testkit.Expect;
import opensuite.testkit.Harness;

import java.util.List;

/** A connection to a server as the page uses it: connect, browse, call, review. */
public final class McpSessionTest {

    public void run() {
        Harness.suite("mcp session");

        Harness.test("connect lists everything and reviews it", () -> {
            try (FakeMcpServer s = new FakeMcpServer()) {
                s.script = FakeMcpServer.wellBehaved();
                McpSession m = new McpSession(s.url(), List.of());
                m.connect();
                Expect.equal(m.info().name(), "demo", "server");
                Expect.equal(m.items(McpItem.Kind.TOOL).size(), 1, "tools");
                Expect.equal(m.items(McpItem.Kind.RESOURCE).size(), 1, "resources");
                Expect.equal(m.items(McpItem.Kind.PROMPT).size(), 1, "prompts");
                Expect.isTrue(m.findings().stream().anyMatch(f -> f.title().contains("without credentials")), "no credentials sent");
                Expect.equal(s.seen.stream().filter(r -> r.rpc().equals("tools/call")).count(), 0L, "connect calls no tool");
            } catch (McpException e) { throw new RuntimeException(e); }
        });

        Harness.test("a list the server does not offer is noted, not fatal", () -> {
            try (FakeMcpServer s = new FakeMcpServer()) {
                s.script = r -> r.rpc().equals("resources/list") || r.rpc().equals("prompts/list")
                        ? Reply.json("{\"jsonrpc\":\"2.0\",\"id\":" + r.id() + ",\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}")
                        : FakeMcpServer.wellBehaved().apply(r);
                McpSession m = new McpSession(s.url(), List.of());
                m.connect();
                Expect.equal(m.items(McpItem.Kind.TOOL).size(), 1, "tools still listed");
                Expect.equal(m.items(McpItem.Kind.RESOURCE).size(), 0, "no resources");
                Expect.isTrue(m.notes().stream().anyMatch(n -> n.contains("resources") && n.contains("Method not found")), m.notes().toString());
            } catch (McpException e) { throw new RuntimeException(e); }
        });

        Harness.test("a server that refuses the handshake fails the connect with its reason", () -> {
            try (FakeMcpServer s = new FakeMcpServer()) {
                s.script = r -> Reply.status(403);
                McpException e = null;
                try { new McpSession(s.url(), List.of()).connect(); } catch (McpException x) { e = x; }
                Expect.isTrue(e != null && e.getMessage().contains("403"), "refused");
            }
        });

        Harness.test("invoke calls the right method for each kind, and only when asked", () -> {
            try (FakeMcpServer s = new FakeMcpServer()) {
                s.script = FakeMcpServer.wellBehaved();
                McpSession m = new McpSession(s.url(), List.of());
                m.connect();
                Expect.isTrue(m.invoke(m.items(McpItem.Kind.TOOL).get(0), "{\"text\":\"x\"}").contains("hi"), "tool");
                Expect.isTrue(m.invoke(m.items(McpItem.Kind.RESOURCE).get(0), "").contains("\"n\""), "resource");
                m.invoke(m.items(McpItem.Kind.PROMPT).get(0), "{\"who\":\"x\"}");
                Expect.isTrue(s.seen.stream().anyMatch(r -> r.rpc().equals("resources/read")), "read");
                Expect.isTrue(s.seen.stream().anyMatch(r -> r.rpc().equals("prompts/get")), "get");
                McpException bad = null;
                try { m.invoke(m.items(McpItem.Kind.TOOL).get(0), "{not json"); } catch (McpException x) { bad = x; }
                Expect.isTrue(bad != null && bad.getMessage().contains("JSON"), "arguments that are not JSON are refused before anything is sent");
                Expect.equal(s.seen.stream().filter(r -> r.rpc().equals("tools/call")).count(), 1L, "the bad call was not sent");
            } catch (McpException e) { throw new RuntimeException(e); }
        });

        Harness.test("the Origin check adds a finding when the server accepts a hostile origin, and says so when it does not", () -> {
            try (FakeMcpServer s = new FakeMcpServer()) {
                s.script = FakeMcpServer.wellBehaved();
                McpSession m = new McpSession(s.url(), List.of());
                m.connect();
                McpReview.Finding f = m.checkOrigin();
                Expect.isTrue(f != null && f.title().contains("Origin") && f.severity() == opensuite.core.Issue.Severity.MEDIUM, "accepted on loopback");
                Expect.isTrue(m.findings().contains(f), "kept with the others");
                Expect.isTrue(m.originExchange() != null && m.originExchange().request().header("Origin") != null, "the evidence is the request that had the Origin");
                Expect.isTrue(m.originExchange().request().header("Authorization") == null, "and carries no credentials here");
                s.script = r -> r.headers().containsKey("origin") ? Reply.status(403) : FakeMcpServer.wellBehaved().apply(r);
                Expect.isTrue(m.checkOrigin() == null, "refused");
                Expect.isTrue(m.notes().stream().anyMatch(n -> n.contains("Origin")), "said");
            } catch (McpException e) { throw new RuntimeException(e); }
        });
    }
}
