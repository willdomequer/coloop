package com.coloop.tool.core;

/** Outcome of one tool call; failures are returned to the model as text, never thrown. */
public record ToolResult(String callId, boolean ok, String content, long durationMs) {
    public ToolResult withDuration(long ms) {
        return new ToolResult(callId, ok, content, ms);
    }
}
