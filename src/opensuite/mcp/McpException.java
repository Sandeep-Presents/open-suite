package opensuite.mcp;

/** Something that went wrong talking to an MCP server, worded for the person using the tool. */
public final class McpException extends Exception {

    private final int code;

    /** @param code the JSON-RPC error code the server sent, or 0 when the failure was not the server's answer */
    McpException(int code, String message) {
        super(message);
        this.code = code;
    }

    McpException(String message) { this(0, message); }

    int code() { return code; }
}
