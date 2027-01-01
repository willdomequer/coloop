package com.coloop.llm.provider;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import com.coloop.llm.model.ChatRequest;
import com.coloop.llm.model.LlmEvent;

/** Provider SPI：流式执行一次聊天请求；列出模型。 */
public interface Provider {
    void stream(ChatRequest request, Consumer<LlmEvent> sink);

    default List<Map<String, Object>> listModels(int timeoutSeconds) {
        return List.of();
    }
}
