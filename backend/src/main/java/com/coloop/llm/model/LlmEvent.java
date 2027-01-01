package com.coloop.llm.model;

import java.util.Map;

/** 与 provider 无关的流事件。 */
public sealed interface LlmEvent {
    record TextDelta(String text) implements LlmEvent {
    }

    record ReasoningDelta(String text) implements LlmEvent {
    }

    record ToolCall(String id, String name, Map<String, Object> arguments) implements LlmEvent {
    }

    /** {@code inputTokens} 为整个 prompt，包含已缓存部分。 */
    record Usage(int inputTokens, int outputTokens, int cacheReadTokens, int cacheWriteTokens) implements LlmEvent {
        public Usage(int inputTokens, int outputTokens) {
            this(inputTokens, outputTokens, 0, 0);
        }
    }

    record StreamEnd(String stopReason) implements LlmEvent {
    }
}
