package com.coloop.security;

import java.util.List;

/** A risky tool call waiting for a human answer. */
public record ApprovalRequest(String id, String runId, String sessionId, String callId, String tool, String rule,
                              String reason, String command, String summary, List<String> options) {
    public static final String ALLOW_ONCE = "allow_once";
    public static final String ALLOW_SESSION = "allow_session";
    public static final String DENY = "deny";
    public static final String TIMEOUT = "timeout";
    public static final List<String> DEFAULT_OPTIONS = List.of(ALLOW_ONCE, ALLOW_SESSION, DENY);
}
