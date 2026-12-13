package opensuite.dominvader;

/**
 * Text holding the canary that reached a place where a page puts text into itself.
 *
 * @param time   when it was reported, in milliseconds since 1970
 * @param page   the address of the page it happened in
 * @param sink   where the text went, such as innerHTML or document.write
 * @param value  the text, cut to a few hundred characters
 * @param stack  the first lines of the script's call stack that led to it
 */
public record DomFinding(long time, String page, String sink, String value, String stack) {}
