package com.coloop.llm.model;

import java.util.Map;

/** Provider-neutral stream events. */
public sealed interface LlmEvent {
    record TextDelta(String text) implements LlmEvent {
    }

    record ReasoningDelta(String text) implements LlmEvent {
    }

    record ToolCall(String id, String name, Map<String, Object> arguments) implements LlmEvent {
    }

    /** {@code inputTokens} is the whole prompt, cached parts included. */
    record Usage(int inputTokens, int outputTokens, int cacheReadTokens, int cacheWriteTokens) implements LlmEvent {
        public Usage(int inputTokens, int outputTokens) {
            this(inputTokens, outputTokens, 0, 0);
        }
    }

    record StreamEnd(String stopReason) implements LlmEvent {
    }
}
