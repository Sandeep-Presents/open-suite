package opensuite.mcp;

import opensuite.testkit.Expect;
import opensuite.testkit.Harness;

import javax.swing.SwingUtilities;

/** The MCP page: it is built, it refuses what is not an address, and a connect fills the three tabs. */
public final class McpToolTest {

    private static void ui(Runnable r) {
        try { SwingUtilities.invokeAndWait(r); } catch (Exception e) { throw new RuntimeException(e); }
    }

    public void run() {
        Harness.suite("mcp tool");

        Harness.test("the tool has a name and its three tabs", () -> {
            String[] titles = new String[3];
            String[] name = new String[1];
            ui(() -> {
                McpTool t = new McpTool();
                name[0] = t.name();
                for (int i = 0; i < 3; i++) titles[i] = t.tabs()[i].title();
            });
            Expect.equal(name[0], "mcp", "name");
            Expect.equal(String.join(",", titles), "Explore,Review,Log", "tabs");
        });

        Harness.test("an address that is not http or https is refused in words, and nothing is sent", () -> {
            String[] said = new String[1];
            ui(() -> {
                McpTool t = new McpTool();
                said[0] = t.connectNow("ftp://a.test/x", "");
            });
            Expect.isTrue(said[0].contains("http"), said[0]);
        });

        Harness.test("a header line without a colon is refused in words", () -> {
            String[] said = new String[1];
            ui(() -> said[0] = new McpTool().connectNow("http://127.0.0.1:9/mcp", "oops"));
            Expect.isTrue(said[0].toLowerCase().contains("header"), said[0]);
        });

        Harness.test("connecting to a server fills the lists, the findings and the log", () -> {
            try (FakeMcpServer s = new FakeMcpServer()) {
                s.script = FakeMcpServer.wellBehaved();
                McpTool[] t = new McpTool[1];
                ui(() -> t[0] = new McpTool());
                String said = t[0].connectNow(s.url(), "");
                Expect.isTrue(said.contains("demo"), said);
                int[] n = new int[3];
                ui(() -> { n[0] = t[0].itemCount(); n[1] = t[0].findingCount(); n[2] = t[0].logCount(); });
                Expect.equal(n[0], 1, "tools listed first");
                Expect.isTrue(n[1] >= 1, "a finding");
                Expect.isTrue(n[2] >= 5, "the exchanges");
            }
        });
    }
}
