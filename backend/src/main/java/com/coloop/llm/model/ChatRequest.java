package com.coloop.llm.model;

import java.util.List;
import java.util.Map;

import lombok.Builder;
import lombok.Value;

/** 一次模型调用。消息采用 OpenAI chat 格式（role/content/tool_calls/tool_call_id）。 */
@Value
@Builder(toBuilder = true)
public class ChatRequest {
    String model;
    List<Map<String, Object>> messages;
    List<Map<String, Object>> tools;
    Double temperature;
    Integer maxTokens;
    String system;
    @Builder.Default
    String toolChoice = "auto";
}
