package opensuite.mcp;

/** What a server said about itself when the session began. */
record ServerInfo(String name, String version, String protocolVersion, String sessionId, String capabilities) { }
