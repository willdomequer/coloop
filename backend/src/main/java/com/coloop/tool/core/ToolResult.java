package com.coloop.tool.core;

/** 一次工具调用的结果；失败以文本形式返回给模型，从不抛出异常。 */
public record ToolResult(String callId, boolean ok, String content, long durationMs) {
    public ToolResult withDuration(long ms) {
        return new ToolResult(callId, ok, content, ms);
    }
}
