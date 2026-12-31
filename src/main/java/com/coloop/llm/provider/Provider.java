package com.coloop.llm.provider;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import com.coloop.llm.model.ChatRequest;
import com.coloop.llm.model.LlmEvent;

/** Provider SPI: stream one chat request; list models. */
public interface Provider {
    void stream(ChatRequest request, Consumer<LlmEvent> sink);

    default List<Map<String, Object>> listModels(int timeoutSeconds) {
        return List.of();
    }
}
