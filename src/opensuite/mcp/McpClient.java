package opensuite.mcp;

import opensuite.core.HttpClient;
import opensuite.core.HttpMessage;
import opensuite.core.HttpService;
import opensuite.spider.Cdp.JsonValue;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A client of an MCP server over Streamable HTTP: one endpoint, a JSON-RPC message in each POST, and a reply that is a JSON body or an
 * event stream. Every request goes through {@link HttpClient}, so the suite's proxy settings, session rules and body limit apply, and
 * every exchange is kept (see {@link #exchanges()}).
 *
 * <p>The client sends only what it is asked to: {@link #initialize()} sends the handshake, and a list or a call sends that one request.
 */
final class McpClient {

    static final String PROTOCOL = "2025-06-18";
    /** The most pages of a list that are followed, so a server that never stops cannot keep the client reading. */
    static final int MOST_PAGES = 20;
    /** How long an event stream is read for the reply, in milliseconds. */
    static final int STREAM_MS = 5000;

    /** Names the client sets itself; a header line with one of these is refused. */
    private static final Set<String> OWN_HEADERS = Set.of("content-type", "accept", "host", "content-length", "transfer-encoding",
            "mcp-session-id", "mcp-protocol-version", "connection");

    /** One request and what came back: the response is null when none did. */
    record Exchange(String method, HttpService service, HttpMessage request, HttpMessage response, long millis, String error) { }

    private final HttpService service;
    private final String path, hostHeader;
    private final boolean loopback;
    private final List<String[]> headers = new ArrayList<>();
    private final HttpClient.Options base;
    private final List<Exchange> exchanges = new CopyOnWriteArrayList<>();
    private final AtomicLong ids = new AtomicLong();
    private volatile String sessionId, protocol;
    private volatile HttpClient.Cancel cancel = new HttpClient.Cancel();

    /** @throws IllegalArgumentException the address is not an http or https address, or a header line is not allowed */
    McpClient(String url, List<String> headerLines) { this(url, headerLines, null); }

    /** As {@link #McpClient(String, List)}, sending with these options (for the suite's session rules) instead of the defaults. */
    McpClient(String url, List<String> headerLines, HttpClient.Options options) {
        URI u;
        try { u = URI.create(url == null ? "" : url.strip()); }
        catch (IllegalArgumentException e) { throw new IllegalArgumentException("that is not an address"); }
        String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) throw new IllegalArgumentException("the address must start with http:// or https://");
        if (u.getUserInfo() != null) throw new IllegalArgumentException("put credentials in a header (for example Authorization: Bearer ...), not in the address");
        String host = u.getHost();
        if (host == null || host.isEmpty()) throw new IllegalArgumentException("the address has no host");
        boolean secure = scheme.equals("https");
        int port = u.getPort() > 0 ? u.getPort() : secure ? 443 : 80;
        this.service = new HttpService(host.startsWith("[") ? host.substring(1, host.length() - 1) : host, port, secure);
        String p = u.getRawPath() == null || u.getRawPath().isEmpty() ? "/" : u.getRawPath();
        this.path = u.getRawQuery() == null ? p : p + "?" + u.getRawQuery();
        this.hostHeader = host + (u.getPort() > 0 && u.getPort() != (secure ? 443 : 80) ? ":" + u.getPort() : "");
        String h = host.toLowerCase(Locale.ROOT);
        this.loopback = h.equals("localhost") || h.equals("[::1]") || h.equals("::1") || h.matches("127(\\.\\d{1,3}){3}");
        for (String line : headerLines) headers.add(parseHeader(line, true));
        this.base = options == null ? new HttpClient.Options() : options;
    }

    /** {@code Name: value} as a pair. {@code own} refuses the names the client sets itself. */
    private static String[] parseHeader(String line, boolean own) {
        int colon = line.indexOf(':');
        String name = colon < 0 ? "" : line.substring(0, colon).strip(), value = colon < 0 ? "" : line.substring(colon + 1).strip();
        if (name.isEmpty() || !name.matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+"))
            throw new IllegalArgumentException("a header line must be Name: value; this one is not: " + line);
        if (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) throw new IllegalArgumentException("a header value cannot contain a line break");
        if (own && OWN_HEADERS.contains(name.toLowerCase(Locale.ROOT)))
            throw new IllegalArgumentException(name + " is set by the tool itself and cannot be replaced");
        return new String[]{name, value};
    }

    HttpService service() { return service; }

    /** The path and query the endpoint is posted to. */
    String path() { return path; }

    boolean isLoopback() { return loopback; }

    /** Whether a header that looks like a credential (authorization, a key, a token, a cookie) is sent with every request. */
    boolean sentCredentials() {
        for (String[] h : headers) {
            String n = h[0].toLowerCase(Locale.ROOT);
            if (n.contains("auth") || n.contains("key") || n.contains("token") || n.equals("cookie")) return true;
        }
        return false;
    }

    List<Exchange> exchanges() { return List.copyOf(exchanges); }

    /** Stop the request that is out, if any. */
    void cancel() { cancel.cancel(); }

    // ---- the protocol ----

    /** The handshake: {@code initialize}, then {@code notifications/initialized}. Keeps the session id the server gives. */
    ServerInfo initialize() throws McpException {
        String params = "{\"protocolVersion\":" + McpMessages.quote(PROTOCOL) + ",\"capabilities\":{},\"clientInfo\":{\"name\":\"Open Suite\",\"version\":\"1\"}}";
        long id = ids.incrementAndGet();
        Exchange x = post("initialize", McpMessages.request(id, "initialize", params), List.of(), false);
        JsonValue result = McpMessages.result(id, contentType(x), text(x.response()));
        String sid = x.response().header("Mcp-Session-Id");
        sessionId = sid == null || sid.isEmpty() ? null : sid;
        JsonValue chosen = result.get("protocolVersion");
        protocol = chosen == null || chosen.asString() == null ? PROTOCOL : chosen.asString();
        post("notifications/initialized", McpMessages.notification("notifications/initialized"), List.of(), true);
        JsonValue info = result.get("serverInfo"), caps = result.get("capabilities");
        return new ServerInfo(field(info, "name"), field(info, "version"), protocol, sessionId == null ? "" : sessionId, caps == null ? "" : caps.raw());
    }

    /** Every item of this kind the server lists, following the cursor for at most {@link #MOST_PAGES} pages. */
    List<McpItem> list(McpItem.Kind kind) throws McpException {
        List<McpItem> out = new ArrayList<>();
        String cursor = null;
        Set<String> cursors = new java.util.HashSet<>();
        for (int page = 0; page < MOST_PAGES; page++) {
            JsonValue result = call(kind.listMethod, cursor == null ? "{}" : "{\"cursor\":" + McpMessages.quote(cursor) + "}");
            out.addAll(McpItem.from(kind, result));
            JsonValue next = result.get("nextCursor");
            String n = next == null ? null : next.asString();
            if (n == null || n.isEmpty() || !cursors.add(n)) break;   // the end, or a cursor already used
            cursor = n;
        }
        return out;
    }

    /** Call a tool. {@code argsJson} is a JSON object, or blank for none. Returns the result as JSON text. */
    String callTool(String name, String argsJson) throws McpException {
        return call("tools/call", "{\"name\":" + McpMessages.quote(name) + ",\"arguments\":" + arguments(argsJson) + "}").raw();
    }

    /** Read a resource. Returns the result as JSON text. */
    String readResource(String uri) throws McpException {
        return call("resources/read", "{\"uri\":" + McpMessages.quote(uri) + "}").raw();
    }

    /** Get a prompt. {@code argsJson} is a JSON object, or blank for none. Returns the result as JSON text. */
    String getPrompt(String name, String argsJson) throws McpException {
        return call("prompts/get", "{\"name\":" + McpMessages.quote(name) + ",\"arguments\":" + arguments(argsJson) + "}").raw();
    }

    /**
     * One {@code initialize} request with these extra header lines, sent outside the session (no session id, no protocol header), for
     * checking how the server treats a header such as Origin. Keeps and returns the exchange; whatever the server answers is not an error.
     */
    Exchange probe(List<String> extraHeaderLines) throws McpException {
        List<String[]> extra = new ArrayList<>();
        for (String line : extraHeaderLines) extra.add(parseHeader(line, true));
        String params = "{\"protocolVersion\":" + McpMessages.quote(PROTOCOL) + ",\"capabilities\":{},\"clientInfo\":{\"name\":\"Open Suite\",\"version\":\"1\"}}";
        return send("initialize", McpMessages.request(ids.incrementAndGet(), "initialize", params), extra, false);
    }

    // ---- sending ----

    private JsonValue call(String method, String paramsJson) throws McpException {
        long id = ids.incrementAndGet();
        Exchange x = post(method, McpMessages.request(id, method, paramsJson), List.of(), true);
        return McpMessages.result(id, contentType(x), text(x.response()));
    }

    /** Send, and fail when the server could not be reached or did not answer with a success status. */
    private Exchange post(String method, String body, List<String[]> extra, boolean inSession) throws McpException {
        Exchange x = send(method, body, extra, inSession);
        checkStatus(x);
        return x;
    }

    private Exchange send(String method, String body, List<String[]> extra, boolean inSession) throws McpException {
        byte[] payload = body.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        StringBuilder head = new StringBuilder("POST " + path + " HTTP/1.1\r\nHost: " + hostHeader + "\r\n"
                + "Content-Type: application/json\r\nAccept: application/json, text/event-stream\r\n");
        if (inSession && protocol != null) head.append("MCP-Protocol-Version: ").append(protocol).append("\r\n");
        if (inSession && sessionId != null) head.append("Mcp-Session-Id: ").append(sessionId).append("\r\n");
        for (String[] h : headers) head.append(h[0]).append(": ").append(h[1]).append("\r\n");
        for (String[] h : extra) head.append(h[0]).append(": ").append(h[1]).append("\r\n");
        head.append("Content-Length: ").append(payload.length).append("\r\n\r\n");
        raw.writeBytes(head.toString().getBytes(StandardCharsets.ISO_8859_1));
        raw.writeBytes(payload);
        HttpMessage request = new HttpMessage(raw.toByteArray());

        HttpClient.Options opt = new HttpClient.Options();
        opt.session = base.session;
        opt.sessionTool = base.sessionTool;
        opt.upstream = base.upstream;
        opt.streamTimeoutMs = STREAM_MS;
        opt.keepAlive = false;
        cancel = new HttpClient.Cancel();
        opt.cancel = cancel;
        long start = System.currentTimeMillis();
        HttpClient.Result r = new HttpClient().send(service, request, opt);
        long ms = System.currentTimeMillis() - start;
        boolean answered = r.response != null && r.error.isEmpty();
        Exchange x = new Exchange(method, service, request, answered ? r.response : null, ms, r.error);
        exchanges.add(x);
        if (!answered) throw new McpException("the server could not be reached: " + (r.error.isEmpty() ? "no answer" : r.error));
        return x;
    }

    private void checkStatus(Exchange x) throws McpException {
        int status = x.response().statusCode();
        if (status < 200 || status > 299) throw new McpException("the server answered HTTP " + status
                + (status == 401 || status == 403 ? " (it wants credentials, or refuses these)"
                : status == 404 && sessionId != null ? " (the session may have ended: connect again)" : ""));
    }

    private static String contentType(Exchange x) {
        String t = x.response().header("Content-Type");
        return t == null ? "" : t;
    }

    private static String text(HttpMessage m) { return new String(m.body(), StandardCharsets.UTF_8); }

    private static String field(JsonValue v, String key) {
        JsonValue c = v == null ? null : v.get(key);
        String s = c == null ? null : c.asString();
        return s == null ? "" : s;
    }

    /** The arguments as typed, once they are known to be a JSON object; {} when blank. */
    private static String arguments(String argsJson) throws McpException {
        String a = argsJson == null ? "" : argsJson.strip();
        if (a.isEmpty()) return "{}";
        try {
            JsonValue v = JsonValue.parse(a);
            // The parser stops at the end of the first value, so text after it would otherwise be sent as typed.
            if (v.isObject() && v.raw().length() == a.length()) return a;
        } catch (RuntimeException e) { /* said below */ }
        throw new McpException("the arguments are not JSON: they must be one JSON object, such as {\"name\": \"value\"}");
    }
}
