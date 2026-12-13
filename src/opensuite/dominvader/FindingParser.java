package opensuite.dominvader;

import opensuite.spider.Cdp.JsonValue;

/**
 * Reads what the page's script reports. The report comes from the page under test, so it is data to be checked, not trusted: it must be
 * a small JSON object with text fields, each cut to a limit, with control characters made harmless, and it must hold the canary.
 */
final class FindingParser {
    private FindingParser() {}

    /** Longest report read, in characters; the script's own cuts keep a real one far below this. */
    static final int MAX_REPORT = 8_192;
    static final int MAX_FIELD = 1_000, MAX_STACK = 2_000;

    /** The finding the report describes, or null when it is not a report of this canary. */
    static DomFinding parse(String payload, String canary, long now) {
        if (payload == null || payload.length() > MAX_REPORT || canary == null || canary.isEmpty()) return null;
        JsonValue o;
        try { o = JsonValue.parse(payload); } catch (RuntimeException notJson) { return null; }
        if (o == null || !o.isObject()) return null;
        String sink = text(o, "sink", 60), value = text(o, "value", MAX_FIELD), stack = text(o, "stack", MAX_STACK), url = text(o, "url", MAX_FIELD);
        if (sink.isEmpty() || !value.contains(canary)) return null;     // a report of something that is not the canary is not one of ours
        return new DomFinding(now, url, sink, value, stack);
    }

    /** The field as text, cut to {@code limit}; empty when it is missing or not text. */
    private static String text(JsonValue o, String key, int limit) {
        JsonValue v = o.get(key);
        if (v == null || !v.isString()) return "";
        String s = v.asString();
        if (s.length() > limit) s = s.substring(0, limit);
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            // Control characters, and the characters that reorder text on screen (a page could make its value read as another address).
            boolean keep = c == '\n' || c == '\t' || (c >= 0x20 && c != 0x7f && !(c >= 0x202A && c <= 0x202E) && !(c >= 0x2066 && c <= 0x2069));
            out.append(keep ? c : '�');
        }
        return out.toString();
    }
}
