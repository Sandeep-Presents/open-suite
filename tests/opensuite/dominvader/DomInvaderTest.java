package opensuite.dominvader;

import opensuite.spider.Cdp.JsonValue;
import opensuite.testkit.Expect;
import opensuite.testkit.Harness;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** DOM Invader: its conversation with the browser, how it reads what a page reports, and the page. A fake browser stands in for the real one. */
public final class DomInvaderTest {

    /** The commands a controller sends, and the means to answer them. */
    private static final class FakeBrowser implements DomInvaderController.Channel {
        final List<String> sent = new ArrayList<>();
        boolean broken;
        @Override public void send(String json) throws IOException {
            if (broken) throw new IOException("closed");
            sent.add(json);
        }
        List<String> methods() {
            List<String> out = new ArrayList<>();
            for (String s : sent) out.add(JsonValue.parse(s).get("method").asString());
            return out;
        }
        JsonValue command(String method) {
            for (String s : sent) if (JsonValue.parse(s).get("method").asString().equals(method)) return JsonValue.parse(s);
            return null;
        }
        int idOf(String method) { return command(method).get("id").asInt(); }
    }

    private static final String CANARY = "osdiabcd1234";

    private final List<DomFinding> found = new ArrayList<>();
    private final AtomicInteger changes = new AtomicInteger();
    private final AtomicInteger ids = new AtomicInteger(1000);

    private DomInvaderController controller() {
        found.clear();
        changes.set(0);
        ids.set(1000);
        return new DomInvaderController(CANARY, found::add, changes::incrementAndGet, () -> 42L, ids::incrementAndGet);
    }

    private static String attached(String session, String type, boolean paused) {
        return "{\"method\":\"Target.attachedToTarget\",\"params\":{\"sessionId\":\"" + session + "\",\"waitingForDebugger\":" + paused
                + ",\"targetInfo\":{\"targetId\":\"T" + session + "\",\"type\":\"" + type + "\",\"url\":\"http://x.test/\"}}}";
    }

    private static String reported(String payload) {
        return "{\"method\":\"Runtime.bindingCalled\",\"sessionId\":\"s1\",\"params\":{\"name\":\"" + DomInvaderController.BINDING
                + "\",\"payload\":" + quote(payload) + ",\"executionContextId\":1}}";
    }

    private static String quote(String s) { return "\"" + opensuite.spider.Cdp.jsonEscape(s) + "\""; }

    private static String report(String sink, String value) {
        return "{\"sink\":" + quote(sink) + ",\"value\":" + quote(value) + ",\"stack\":\"at a\\nat b\",\"url\":\"http://x.test/p\"}";
    }

    public void run() {
        Harness.suite("dom invader");

        Harness.test("switching on asks the browser to hand over every page, and attaches to those already open but not to workers", () -> {
            FakeBrowser b = new FakeBrowser();
            DomInvaderController c = controller();
            c.enable(b);
            Expect.equal(b.methods(), List.of("Target.setAutoAttach", "Target.getTargets"), "auto-attach, then ask what is open");
            JsonValue auto = b.command("Target.setAutoAttach").get("params");
            Expect.isTrue(auto.get("autoAttach").asBoolean() && auto.get("waitForDebuggerOnStart").asBoolean() && auto.get("flatten").asBoolean(),
                    "new pages wait for the script and are reached as flat sessions");
            c.onMessage("{\"id\":" + b.idOf("Target.getTargets") + ",\"result\":{\"targetInfos\":[{\"targetId\":\"P1\",\"type\":\"page\"},"
                    + "{\"targetId\":\"W1\",\"type\":\"service_worker\"},{\"targetId\":\"P2\",\"type\":\"page\"},{\"type\":\"page\"}]}}");
            int attach = 0;
            for (String m : b.methods()) if (m.equals("Target.attachToTarget")) attach++;
            Expect.equal(attach, 2, "the two pages with an id are attached to; the worker and the one with no id are not");
            Expect.isTrue(c.enabled(), "on");
        });

        Harness.test("a page that attaches gets the script, the binding and the pause is lifted last; a worker is let go and not instrumented", () -> {
            FakeBrowser b = new FakeBrowser();
            DomInvaderController c = controller();
            c.enable(b);
            b.sent.clear();
            c.onMessage(attached("s1", "page", true));
            Expect.equal(b.methods(), List.of("Runtime.enable", "Runtime.addBinding", "Target.setAutoAttach", "Page.addScriptToEvaluateOnNewDocument", "Runtime.runIfWaitingForDebugger"),
                    "in this order, so the page runs only once it is watched");
            for (String s : b.sent) Expect.equal(JsonValue.parse(s).get("sessionId").asString(), "s1", "each command is for that page's session");
            JsonValue add = b.command("Page.addScriptToEvaluateOnNewDocument").get("params");
            String script = add.get("source").asString();
            Expect.isTrue(script.contains("'" + CANARY + "'") && script.contains("window['" + DomInvaderController.BINDING + "']"), "the canary and the binding are in the script");
            Expect.isFalse(script.contains("__CANARY__") || script.contains("__BINDING__"), "no placeholder is left");
            Expect.isTrue(add.get("runImmediately").asBoolean(), "and it runs in the page that is already there");
            Expect.equal(b.command("Runtime.addBinding").get("params").get("name").asString(), DomInvaderController.BINDING, "the binding is named");
            Expect.equal(c.pages(), 1, "one page looked after");
            Expect.isTrue(changes.get() >= 1, "and the page is told");
            b.sent.clear();
            c.onMessage(attached("w1", "service_worker", true));
            Expect.equal(b.methods(), List.of("Runtime.runIfWaitingForDebugger"), "a worker is only let go");
            c.onMessage(attached("w2", "service_worker", false));
            Expect.equal(b.methods().size(), 1, "one that was not waiting is left alone");
            b.sent.clear();
            c.onMessage(attached("s1", "page", false));
            Expect.isTrue(b.sent.isEmpty(), "the same session twice is instrumented once");
            c.onMessage(attached("f1", "iframe", false));
            Expect.equal(c.pages(), 2, "a frame in another process is looked after too");
        });

        Harness.test("the script as sent is the script, in JSON that survives its quotes and line ends", () -> {
            FakeBrowser b = new FakeBrowser();
            DomInvaderController c = controller();
            c.enable(b);
            c.onMessage(attached("s1", "page", false));
            String sent = b.command("Page.addScriptToEvaluateOnNewDocument").get("params").get("source").asString();
            Expect.isTrue(sent.contains("\n") && sent.contains("'use strict'") && sent.contains("\\n"), "line ends, quotes and an escaped line end in the code came through");
            Expect.isTrue(sent.length() > 2000, "the whole script: " + sent.length());
        });

        Harness.test("a report that holds the canary becomes a finding, and anything else a page says is dropped", () -> {
            FakeBrowser b = new FakeBrowser();
            DomInvaderController c = controller();
            c.enable(b);
            c.onMessage(reported(report("innerHTML", "<b>" + CANARY + "</b>")));
            Expect.equal(found.size(), 1, "one finding");
            DomFinding f = found.get(0);
            Expect.equal(f.sink(), "innerHTML", "sink");
            Expect.equal(f.value(), "<b>" + CANARY + "</b>", "value");
            Expect.equal(f.page(), "http://x.test/p", "page");
            Expect.equal(f.stack(), "at a\nat b", "stack");
            Expect.equal(f.time(), 42L, "when");
            c.onMessage(reported(report("innerHTML", "<b>another page's text</b>")));
            c.onMessage(reported(report("", "has " + CANARY)));
            c.onMessage(reported("not json at all"));
            c.onMessage(reported("[1,2]"));
            c.onMessage(reported("{\"sink\":5,\"value\":" + quote(CANARY) + "}"));
            c.onMessage(reported(report("x", "a".repeat(FindingParser.MAX_REPORT) + CANARY)));
            c.onMessage("{\"method\":\"Runtime.bindingCalled\",\"params\":{\"name\":\"someOtherBinding\",\"payload\":" + quote(report("x", CANARY)) + "}}");
            c.onMessage("{\"method\":\"Runtime.bindingCalled\",\"params\":{\"name\":\"" + DomInvaderController.BINDING + "\"}}");
            c.onMessage("{\"method\":\"Runtime.bindingCalled\"}");
            Expect.equal(found.size(), 1, "none of those is a finding");
        });

        Harness.test("what a page reports is cut and cleaned before it is shown", () -> {
            DomFinding f = FindingParser.parse("{\"sink\":\"" + "s".repeat(500) + "\",\"value\":" + quote(CANARY + "\u0000\u001b[31m\r\u007f ok\ttab\nline" + "v".repeat(2000))
                    + ",\"stack\":" + quote("x".repeat(2500)) + ",\"url\":" + quote("u".repeat(1500)) + "}", CANARY, 1);
            Expect.notNull(f, "a long report that is under the limit is read");
            Expect.equal(f.sink().length(), 60, "sink cut");
            Expect.equal(f.value().length(), FindingParser.MAX_FIELD, "value cut");
            Expect.equal(f.stack().length(), FindingParser.MAX_STACK, "stack cut");
            Expect.equal(f.page().length(), FindingParser.MAX_FIELD, "page cut");
            Expect.isTrue(f.value().startsWith(CANARY + "��[31m�� ok\ttab\nline"), "control characters made harmless, tab and line feed kept: " + f.value().substring(0, 30).replace("\n", "|"));
            Expect.isNull(FindingParser.parse(null, CANARY, 1), "nothing");
            Expect.isNull(FindingParser.parse(report("a", CANARY), "", 1), "no canary");
            Expect.isNull(FindingParser.parse(report("a", CANARY), null, 1), "null canary");
            Expect.notNull(FindingParser.parse("{\"sink\":\"a\",\"value\":" + quote("é中 " + CANARY) + "}", CANARY, 1), "non-ASCII text");
        });

        Harness.test("switching off takes the script out, lets the pages go and stops the findings; off and on again starts afresh", () -> {
            FakeBrowser b = new FakeBrowser();
            DomInvaderController c = controller();
            c.enable(b);
            c.onMessage(attached("s1", "page", false));
            c.onMessage("{\"id\":" + b.idOf("Page.addScriptToEvaluateOnNewDocument") + ",\"result\":{\"identifier\":\"script-7\"}}");
            b.sent.clear();
            c.disable();
            Expect.isTrue(b.methods().contains("Target.setAutoAttach") && b.methods().contains("Page.removeScriptToEvaluateOnNewDocument") && b.methods().contains("Target.detachFromTarget"),
                    "auto-attach off, the script removed, the page let go: " + b.methods());
            Expect.equal(b.command("Page.removeScriptToEvaluateOnNewDocument").get("params").get("identifier").asString(), "script-7", "the script it added");
            Expect.isFalse(b.command("Target.setAutoAttach").get("params").get("autoAttach").asBoolean(), "no more pages are handed over");
            Expect.isFalse(c.enabled(), "off");
            Expect.equal(c.pages(), 0, "no pages");
            b.sent.clear();
            c.onMessage(attached("s2", "page", true));
            Expect.equal(b.methods(), List.of("Runtime.runIfWaitingForDebugger"), "a page that attaches after switching off, held for the debugger, is let go and not instrumented");
            b.sent.clear();
            c.onMessage(attached("s2", "page", false));
            Expect.isTrue(b.sent.isEmpty(), "…and one that is not held is not touched");
            c.disable();
            Expect.isTrue(b.sent.isEmpty(), "switching off twice does nothing");
            c.enable(b);
            c.onMessage(attached("s3", "page", false));
            Expect.equal(c.pages(), 1, "and on again, a fresh start");
        });

        Harness.test("a page that goes away, a browser that closes, a channel that breaks, and messages that make no sense, do no harm", () -> {
            FakeBrowser b = new FakeBrowser();
            DomInvaderController c = controller();
            c.enable(b);
            c.onMessage(attached("s1", "page", false));
            c.onMessage(attached("s2", "page", false));
            c.onMessage("{\"method\":\"Target.detachedFromTarget\",\"params\":{\"sessionId\":\"s1\"}}");
            Expect.equal(c.pages(), 1, "one page less");
            c.onMessage("{\"method\":\"Target.detachedFromTarget\",\"params\":{\"sessionId\":\"nobody\"}}");
            c.onMessage("{\"method\":\"Target.detachedFromTarget\"}");
            Expect.equal(c.pages(), 1, "an unknown or missing session changes nothing");
            c.closed();
            Expect.equal(c.pages(), 0, "a closed browser has no pages");
            b.sent.clear();
            c.disable();
            Expect.isTrue(b.sent.isEmpty(), "nothing is sent to a browser that has gone");
            FakeBrowser broken = new FakeBrowser();
            broken.broken = true;
            DomInvaderController d = controller();
            d.enable(broken);
            d.onMessage(attached("s1", "page", true));
            d.disable();
            for (String junk : new String[]{ "", "x", "null", "[]", "{}", "{\"id\":\"a\"}", "{\"id\":99999}", "{\"method\":5}", "{\"method\":\"Target.attachedToTarget\"}",
                    "{\"method\":\"Target.attachedToTarget\",\"params\":{\"sessionId\":5}}", "{\"id\":1,\"result\":5}" })
                c.onMessage(junk);
        });

        Harness.test("the number of pages looked after is limited, and the pages over it are let go", () -> {
            FakeBrowser b = new FakeBrowser();
            DomInvaderController c = controller();
            c.enable(b);
            for (int i = 0; i < DomInvaderController.MAX_SESSIONS + 10; i++) c.onMessage(attached("s" + i, "page", true));
            Expect.equal(c.pages(), DomInvaderController.MAX_SESSIONS, "no more than the limit");
            int released = 0;
            for (String s : b.sent) { JsonValue m = JsonValue.parse(s); if (m.get("method").asString().equals("Runtime.runIfWaitingForDebugger")) released++; }
            Expect.equal(released, DomInvaderController.MAX_SESSIONS + 10, "every page that was waiting was let go, those over the limit unwatched");
        });

        Harness.test("reports that come faster than the limit are dropped and counted, and counting starts again each second", () -> {
            long[] now = { 1_000 };
            List<DomFinding> got = new ArrayList<>();
            DomInvaderController c = new DomInvaderController(CANARY, got::add, () -> { }, () -> now[0], ids::incrementAndGet);
            c.enable(new FakeBrowser());
            for (int i = 0; i < DomInvaderController.MAX_REPORTS_PER_SECOND + 40; i++) c.onMessage(reported(report("innerHTML", CANARY + i)));
            Expect.equal(got.size(), DomInvaderController.MAX_REPORTS_PER_SECOND, "no more than the limit in a second");
            Expect.equal(c.dropped(), 40L, "the rest counted");
            c.onMessage(reported("{\"sink\":\"x\",\"value\":\"not the canary\"}"));
            Expect.equal(c.dropped(), 40L, "a report that is not of the canary does not count against the page");
            now[0] += 1_000;
            c.onMessage(reported(report("innerHTML", CANARY + "later")));
            Expect.equal(got.size(), DomInvaderController.MAX_REPORTS_PER_SECOND + 1, "a new second, a new allowance");
            now[0] -= 5_000;                                              // a clock that went back must not stop it for good
            c.onMessage(reported(report("innerHTML", CANARY + "back")));
            Expect.equal(got.size(), DomInvaderController.MAX_REPORTS_PER_SECOND + 2, "…and a clock that went back is not a reason to stop");
        });

        Harness.test("the allowance is for each page: a noisy one does not use up another's", () -> {
            long[] now = { 5_000 };
            List<DomFinding> got = new ArrayList<>();
            DomInvaderController c = new DomInvaderController(CANARY, got::add, () -> { }, () -> now[0], ids::incrementAndGet);
            c.enable(new FakeBrowser());
            String noisy = "{\"method\":\"Runtime.bindingCalled\",\"sessionId\":\"noisy\",\"params\":{\"name\":\"" + DomInvaderController.BINDING + "\",\"payload\":" + quote(report("innerHTML", CANARY)) + "}}";
            String quiet = noisy.replace("\"noisy\"", "\"quiet\"");
            for (int i = 0; i < DomInvaderController.MAX_REPORTS_PER_SECOND * 3; i++) c.onMessage(noisy);
            c.onMessage(quiet);
            Expect.equal(got.size(), DomInvaderController.MAX_REPORTS_PER_SECOND + 1, "the quiet page's one report came through after the noisy page used up its own");
        });

        Harness.test("a message that calls the binding with a huge payload is dropped before it is read, and the page's console events are not read at all", () -> {
            FakeBrowser b = new FakeBrowser();
            DomInvaderController c = controller();
            c.enable(b);
            String huge = "{\"method\":\"Runtime.bindingCalled\",\"sessionId\":\"s1\",\"params\":{\"name\":\"" + DomInvaderController.BINDING + "\",\"payload\":\"" + "a".repeat(DomInvaderController.MAX_BINDING_MESSAGE) + CANARY + "\"}}";
            c.onMessage(huge);
            Expect.equal(found.size(), 0, "not a finding");
            Expect.equal(c.dropped(), 1L, "and counted");
            c.onMessage("{\"method\":\"Runtime.consoleAPICalled\",\"params\":{\"type\":\"log\",\"args\":[]}}");
            c.onMessage("{\"method\":\"Runtime.executionContextCreated\",\"params\":{}}");
            Expect.equal(c.dropped(), 1L, "console and context events are ignored, not counted");
            int asked = b.idOf("Target.getTargets");
            b.sent.clear();
            c.onMessage("{\"id\":" + asked + ",\"result\":{\"targetInfos\":[{\"targetId\":\"P1\",\"type\":\"page\",\"title\":\"\\\"method\\\":\\\"Runtime.x\"}]}}");
            Expect.equal(b.methods(), List.of("Target.attachToTarget"), "an answer that mentions Runtime. in a page title is still read");
        });

        Harness.test("commands use the shared numbers, and are sent after the lock is let go, so a channel that waits cannot stop the controller", () -> {
            FakeBrowser fb = new FakeBrowser();
            DomInvaderController[] holder = new DomInvaderController[1];
            boolean[] reentered = { true };
            DomInvaderController.Channel blocking = json -> {
                // while a command is being sent, another thread uses the controller: this deadlocks if the send is made under the lock
                Thread other = new Thread(() -> holder[0].pages());
                other.setDaemon(true);
                other.start();
                try { other.join(5000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                if (other.isAlive()) reentered[0] = false;                  // still waiting for the lock while the command is being sent
                fb.sent.add(json);
            };
            holder[0] = controller();
            holder[0].enable(blocking);
            holder[0].onMessage(attached("s1", "page", true));
            Expect.isTrue(reentered[0], "the controller could be used while a command was being sent");
            Expect.equal(JsonValue.parse(fb.sent.get(0)).get("id").asInt(), 1001, "the first command takes the next number of the shared source");
            java.util.Set<Integer> numbers = new java.util.HashSet<>();
            for (String s : fb.sent) Expect.isTrue(numbers.add(JsonValue.parse(s).get("id").asInt()), "no number twice");
            Expect.equal(numbers.size(), fb.sent.size(), "each command has its own");
            DomInvaderController other = controller();
            other.enable(fb);
            Expect.isTrue(other != null && fb.sent.size() > numbers.size(), "another sender's commands go on after");
        });

        Harness.test("switching on twice starts afresh instead of watching pages twice", () -> {
            FakeBrowser b = new FakeBrowser();
            DomInvaderController c = controller();
            c.enable(b);
            c.onMessage(attached("s1", "page", false));
            c.enable(b);
            Expect.equal(c.pages(), 0, "the pages of the first time are forgotten");
            c.onMessage(attached("s1", "page", false));
            Expect.equal(c.pages(), 1, "and attach again");
        });

        Harness.test("pages over the limit are counted, so the tool can say they went unwatched", () -> {
            FakeBrowser b = new FakeBrowser();
            DomInvaderController c = controller();
            c.enable(b);
            for (int i = 0; i < DomInvaderController.MAX_SESSIONS + 3; i++) c.onMessage(attached("s" + i, "page", false));
            Expect.equal(c.overLimit(), 3L, "three over");
        });

        Harness.test("a command over the channel must be one of the few DOM Invader needs", () -> {
            Expect.isFalse(opensuite.proxy.NewTabPage.send("{\"id\":1,\"method\":\"Runtime.evaluate\",\"params\":{}}"), "no channel yet: nothing goes");
            for (String allowed : new String[]{ "Target.setAutoAttach", "Runtime.addBinding", "Page.addScriptToEvaluateOnNewDocument" })
                Expect.isTrue(opensuite.proxy.NewTabPage.ALLOWED.contains(allowed), allowed + " may be sent");
            for (String denied : new String[]{ "Runtime.evaluate", "Runtime.callFunctionOn", "Page.navigate", "Network.getCookies", "Network.getAllCookies", "Page.captureScreenshot",
                    "DOM.getDocument", "Storage.getCookies", "Fetch.enable", "Target.createTarget", "Browser.close", "Page.addScriptToEvaluateOnLoad" })
                Expect.isFalse(opensuite.proxy.NewTabPage.ALLOWED.contains(denied), denied + " may not");
            int a = opensuite.proxy.NewTabPage.nextId(), b = opensuite.proxy.NewTabPage.nextId();
            Expect.equal(b, a + 1, "numbers go up one at a time, for everyone");
        });

        Harness.test("text that reorders what is shown is made harmless in what a page reports", () -> {
            DomFinding f = FindingParser.parse("{\"sink\":\"a\\u202eb\",\"value\":" + quote(CANARY + "\u202etxt.exe\u2066x\u2069") + ",\"url\":\"\"}", CANARY, 1);
            Expect.notNull(f, "read");
            Expect.equal(f.value(), CANARY + "\uFFFDtxt.exe\uFFFDx\uFFFD", "bidi controls replaced");
            Expect.equal(f.sink(), "a\uFFFDb", "in the sink too");
        });

        Harness.test("a canary is twelve letters and digits, and a different one each time", () -> {
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (int i = 0; i < 50; i++) {
                String c = DomInvaderController.newCanary();
                Expect.isTrue(c.matches("osdi[a-z0-9]{8}"), "its shape: " + c);
                seen.add(c);
            }
            Expect.equal(seen.size(), 50, "no two alike");
        });

        Harness.test("the browser's channel tells listeners every message and when it opens and closes, and has none to send to before it does", () -> {
            Expect.isFalse(opensuite.proxy.NewTabPage.connected(), "no browser, no channel");
            Expect.isFalse(opensuite.proxy.NewTabPage.send("{}"), "nothing to send to");
            List<String> got = new ArrayList<>(), events = new ArrayList<>();
            java.util.function.Consumer<String> l = got::add;
            Runnable opened = () -> events.add("opened"), closed = () -> events.add("closed");
            opensuite.proxy.NewTabPage.listen(l);
            opensuite.proxy.NewTabPage.watchChannel(opened, closed);
            try {
                Class<?> live = Class.forName("opensuite.proxy.NewTabPage$Live"), source = Class.forName("opensuite.proxy.NewTabPage$Source");
                java.lang.reflect.Constructor<?> k = live.getDeclaredConstructor();
                k.setAccessible(true);
                Object mine = k.newInstance();
                java.util.Iterator<String> messages = List.of("{\"method\":\"Target.targetDestroyed\",\"params\":{}}", "not json", "{\"method\":\"X\"}").iterator();
                Object from = java.lang.reflect.Proxy.newProxyInstance(source.getClassLoader(), new Class<?>[]{ source }, (proxy, method, args) -> messages.hasNext() ? messages.next() : null);
                java.lang.reflect.Method pump = opensuite.proxy.NewTabPage.class.getDeclaredMethod("pump", live, java.io.OutputStream.class, source, String.class);
                pump.setAccessible(true);
                pump.invoke(null, mine, java.io.OutputStream.nullOutputStream(), from, "http://start/");
                Expect.equal(got.size(), 3, "all three messages reached the listener, whatever the browser's own handling does with them");
                Expect.equal(events, List.of("opened", "closed"), "opened, then closed when the browser's messages ended");
            } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
            finally {
                opensuite.proxy.NewTabPage.unlisten(l);
                opensuite.proxy.NewTabPage.unwatchChannel(opened, closed);
            }
        });

        Harness.test("the tool: findings are listed and kept to a limit, the canary is shown, and it is off until switched on", () -> {
            if (java.awt.GraphicsEnvironment.isHeadless()) return;
            try {
                DomInvaderTool tool = new DomInvaderTool();
                tool.init(new opensuite.core.SuiteContext());
                java.awt.Container[] page = new java.awt.Container[1];
                javax.swing.SwingUtilities.invokeAndWait(() -> page[0] = (java.awt.Container) tool.tabs()[0].component());
                javax.swing.JTextField canary = find(page[0], javax.swing.JTextField.class);
                Expect.isTrue(canary.getText().matches("osdi[a-z0-9]{8}") && !canary.isEditable(), "the canary is shown and cannot be changed by typing");
                Expect.notNull(label(page[0], "Off."), "it says it is off");
                java.lang.reflect.Method add = DomInvaderTool.class.getDeclaredMethod("add", DomFinding.class);
                add.setAccessible(true);
                javax.swing.SwingUtilities.invokeAndWait(() -> {
                    try {
                        for (int i = 0; i < DomInvaderTool.MAX_FINDINGS + 5; i++) add.invoke(tool, new DomFinding(i, "http://x.test/", "innerHTML", "v" + i, ""));
                    } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
                });
                Expect.equal(tool.findingCount(), DomInvaderTool.MAX_FINDINGS, "the oldest are dropped at the limit");
                javax.swing.JTable table = find(page[0], javax.swing.JTable.class);
                javax.swing.SwingUtilities.invokeAndWait(() -> {
                    table.setRowSelectionInterval(0, 0);
                    Expect.isTrue(table.getValueAt(0, 3).toString().contains("v5"), "the first row is the oldest kept: " + table.getValueAt(0, 3));
                });
                javax.swing.SwingUtilities.invokeAndWait(tool::shutdown);
            } catch (Exception e) { throw new RuntimeException(e); }
        });
    }

    private static javax.swing.JLabel label(java.awt.Container c, String text) {
        for (java.awt.Component k : c.getComponents()) {
            if (k instanceof javax.swing.JLabel l && text.equals(l.getText())) return l;
            if (k instanceof java.awt.Container kc) { javax.swing.JLabel in = label(kc, text); if (in != null) return in; }
        }
        return null;
    }

    private static <T extends java.awt.Component> T find(java.awt.Container c, Class<T> type) {
        for (java.awt.Component k : c.getComponents()) {
            if (type.isInstance(k)) return type.cast(k);
            if (k instanceof java.awt.Container kc) { T in = find(kc, type); if (in != null) return in; }
        }
        return null;
    }
}
