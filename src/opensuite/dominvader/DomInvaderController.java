package opensuite.dominvader;

import opensuite.spider.Cdp;
import opensuite.spider.Cdp.JsonValue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;

/**
 * Puts the DOM Invader script into every page and frame of the built-in browser, over its control channel, and turns what the script
 * reports into findings. It speaks the DevTools protocol through a {@link Channel} and is told the browser's messages one by one with
 * {@link #onMessage}, so it can be driven by a fake browser. Safe to use from the thread that delivers messages and the one that switches it:
 * commands are made under the controller's lock and sent after it is let go, so a channel that waits (a full pipe) cannot stop the thread
 * that would empty it.
 */
public final class DomInvaderController {

    /** Where the commands go. */
    public interface Channel { void send(String json) throws IOException; }

    /** The name of the function the browser gives every page for its report. */
    static final String BINDING = "osDomInvaderReport";

    /** Most pages looked after at once. */
    static final int MAX_SESSIONS = 200;

    /**
     * Most reports taken from one page in any one second. The script keeps to far fewer, but a page can call the binding itself as
     * fast as it likes; the rest are counted and dropped, and one noisy page does not use up what another is allowed.
     */
    static final int MAX_REPORTS_PER_SECOND = 100;

    /** A message that calls the binding and is longer than this is dropped without being read: a report is a few kilobytes. */
    static final int MAX_BINDING_MESSAGE = 4 * FindingParser.MAX_REPORT;

    private final String canary;
    private final String script;
    private final Consumer<DomFinding> found;
    private final Runnable changed;
    private final LongSupplier clock;
    private final IntSupplier ids;

    private Channel channel;
    private boolean on;
    private long dropped, overLimit;
    private final List<String> outbox = new ArrayList<>();
    /** Each session we look after: its script's identifier once the browser has said it, or null. */
    private final Map<String, String> sessions = new HashMap<>();
    /** The second a session's reports are being counted in, and how many have come in it. */
    private final Map<String, long[]> windows = new HashMap<>();
    /** What to do with the answer to a command, by its id. */
    private final Map<Integer, Consumer<JsonValue>> waiting = new HashMap<>();

    /**
     * @param canary  the text to look for
     * @param found   told of each finding, on the thread that delivered the message
     * @param changed told when the number of pages looked after changes
     * @param ids     the numbers commands are given: the same source as every other sender on the channel, so no answer is taken for another's
     */
    public DomInvaderController(String canary, Consumer<DomFinding> found, Runnable changed, LongSupplier clock, IntSupplier ids) {
        this.canary = canary;
        this.found = found;
        this.changed = changed;
        this.clock = clock;
        this.ids = ids;
        this.script = loadScript().replace("__CANARY__", canary).replace("__BINDING__", BINDING);
    }

    /** A new canary: text no page or user has any reason to hold, that is also safe in any place text can go. */
    public static String newCanary() {
        String letters = "abcdefghijklmnopqrstuvwxyz0123456789";
        java.security.SecureRandom random = new java.security.SecureRandom();
        StringBuilder sb = new StringBuilder("osdi");
        for (int i = 0; i < 8; i++) sb.append(letters.charAt(random.nextInt(letters.length())));
        return sb.toString();
    }

    public String canary() { return canary; }

    private static String loadScript() {
        try (InputStream in = DomInvaderController.class.getResourceAsStream("hook.js")) {
            if (in == null) throw new IllegalStateException("hook.js is missing from the build");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) { throw new IllegalStateException(e); }
    }

    /** Start looking at every page of the browser the channel leads to: those open, and those opened later. */
    public void enable(Channel channel) {
        synchronized (this) {
            this.channel = channel;
            on = true;
            sessions.clear();                                        // a second switching on is a fresh start, not pages twice
            windows.clear();
            waiting.clear();
            queue(null, "Target.setAutoAttach", "{\"autoAttach\":true,\"waitForDebuggerOnStart\":true,\"flatten\":true}", null);
            queue(null, "Target.getTargets", "{}", result -> {
                JsonValue infos = result == null ? null : result.get("targetInfos");
                if (infos == null || !infos.isArray()) return;
                for (JsonValue info : infos.asArray()) {
                    String type = str(info, "type"), id = str(info, "targetId");
                    if ("page".equals(type) && id != null)
                        queue(null, "Target.attachToTarget", "{\"targetId\":\"" + Cdp.jsonEscape(id) + "\",\"flatten\":true}", null);
                }
            });
        }
        flush();
    }

    /** Stop: take the script out of the pages it is in for their next load, and let the browser go. */
    public void disable() {
        synchronized (this) {
            if (!on) return;
            on = false;
            queue(null, "Target.setAutoAttach", "{\"autoAttach\":false,\"waitForDebuggerOnStart\":false,\"flatten\":true}", null);
            for (Map.Entry<String, String> s : sessions.entrySet()) {
                if (s.getValue() != null)
                    queue(s.getKey(), "Page.removeScriptToEvaluateOnNewDocument", "{\"identifier\":\"" + Cdp.jsonEscape(s.getValue()) + "\"}", null);
                queue(null, "Target.detachFromTarget", "{\"sessionId\":\"" + Cdp.jsonEscape(s.getKey()) + "\"}", null);
            }
            sessions.clear();
            windows.clear();
            waiting.clear();
        }
        flush();
        changed.run();
    }

    public synchronized boolean enabled() { return on; }

    /** How many pages and frames are looked after now. */
    public synchronized int pages() { return sessions.size(); }

    /** The browser went away: everything about its pages is forgotten, and switching on again starts afresh. */
    public void closed() {
        synchronized (this) {
            sessions.clear();
            windows.clear();
            waiting.clear();
            outbox.clear();
            channel = null;
        }
        changed.run();
    }

    /** How many reports were dropped for being too large or coming too fast. */
    public synchronized long dropped() { return dropped; }

    /** How many pages were left unwatched because {@link #MAX_SESSIONS} were already. */
    public synchronized long overLimit() { return overLimit; }

    /** One message from the browser. */
    public void onMessage(String json) {
        if (json == null) return;
        boolean binding = json.indexOf("Runtime.bindingCalled") >= 0;
        if (binding && json.length() > MAX_BINDING_MESSAGE) { synchronized (this) { dropped++; } return; }   // not read: it could be tens of megabytes
        // Enabling Runtime brings the page's console and contexts too, which are of no use here.
        if (!binding && json.indexOf("\"method\":\"Runtime.") >= 0) return;
        JsonValue m;
        try { m = JsonValue.parse(json); } catch (RuntimeException e) { return; }
        if (m == null || !m.isObject()) return;
        JsonValue id = m.get("id");
        if (id != null && id.isNumber()) { answer(id.asInt(), m.get("result")); flush(); return; }
        String method = str(m, "method");
        if (method == null) return;
        JsonValue params = m.get("params");
        switch (method) {
            case "Target.attachedToTarget" -> { attached(params); flush(); }
            case "Target.detachedFromTarget" -> detached(params == null ? null : str(params, "sessionId"));
            case "Runtime.bindingCalled" -> reported(str(m, "sessionId"), params);
            default -> { }
        }
    }

    private void answer(int id, JsonValue result) {
        Consumer<JsonValue> then;
        synchronized (this) { then = waiting.remove(id); }
        if (then != null) {
            synchronized (this) { then.accept(result); }
        }
    }

    private void attached(JsonValue params) {
        boolean changedPages = false;
        synchronized (this) {
            if (params == null) return;
            String session = str(params, "sessionId");
            JsonValue info = params.get("targetInfo");
            String type = info == null ? null : str(info, "type");
            JsonValue waits = params.get("waitingForDebugger");
            boolean paused = waits != null && waits.isBoolean() && waits.asBoolean();
            if (session == null) return;
            boolean ours = on && ("page".equals(type) || "iframe".equals(type));
            if (ours && !sessions.containsKey(session)) {
                if (sessions.size() >= MAX_SESSIONS) {
                    overLimit++;
                } else {
                    sessions.put(session, null);
                    changedPages = true;
                    queue(session, "Runtime.enable", "{}", null);          // the browser reports a page's calls to the binding only to a client that has enabled Runtime
                    queue(session, "Runtime.addBinding", "{\"name\":\"" + BINDING + "\"}", null);
                    queue(session, "Target.setAutoAttach", "{\"autoAttach\":true,\"waitForDebuggerOnStart\":true,\"flatten\":true}", null);   // frames in other processes
                    queue(session, "Page.addScriptToEvaluateOnNewDocument", "{\"source\":\"" + Cdp.jsonEscape(script) + "\",\"runImmediately\":true}", result -> {
                        String identifier = result == null ? null : str(result, "identifier");
                        if (sessions.containsKey(session)) sessions.put(session, identifier);
                    });
                }
            }
            // A page the browser holds for the debugger always goes on, whether it is watched or not: one that waits would never load.
            if (paused) queue(session, "Runtime.runIfWaitingForDebugger", "{}", null);
        }
        if (changedPages) changed.run();
    }

    private void detached(String session) {
        boolean was;
        synchronized (this) {
            was = session != null && sessions.remove(session) != null;
            if (session != null) windows.remove(session);
        }
        if (was) changed.run();
    }

    private void reported(String session, JsonValue params) {
        if (params == null || !BINDING.equals(str(params, "name"))) return;
        long now = clock.getAsLong();
        DomFinding f = FindingParser.parse(str(params, "payload"), canary, now);
        if (f == null) return;                                       // only what is a report of the canary counts against a page's allowance
        synchronized (this) {
            long[] w = windows.computeIfAbsent(session == null ? "" : session, k -> new long[2]);
            if (now - w[0] >= 1000 || now < w[0]) { w[0] = now; w[1] = 0; }
            if (++w[1] > MAX_REPORTS_PER_SECOND) { dropped++; return; }
        }
        found.accept(f);
    }

    /** Make a command to be sent when the lock is let go. Called with the lock held. */
    private void queue(String session, String method, String params, Consumer<JsonValue> then) {
        if (channel == null) return;
        int id = ids.getAsInt();
        if (then != null) waiting.put(id, then);
        outbox.add("{\"id\":" + id + (session == null ? "" : ",\"sessionId\":\"" + Cdp.jsonEscape(session) + "\"")
                + ",\"method\":\"" + method + "\",\"params\":" + params + "}");
    }

    /** Send what was queued. A channel that cannot take it is the browser having gone, which {@link #closed} deals with. */
    private void flush() {
        List<String> batch;
        Channel to;
        synchronized (this) {
            if (outbox.isEmpty()) return;
            batch = new ArrayList<>(outbox);
            outbox.clear();
            to = channel;
        }
        if (to == null) return;
        for (String command : batch) {
            try { to.send(command); }
            catch (IOException gone) { return; }
        }
    }

    private static String str(JsonValue o, String key) {
        JsonValue v = o == null ? null : o.get(key);
        return v != null && v.isString() ? v.asString() : null;
    }
}
