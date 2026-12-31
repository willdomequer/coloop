package com.coloop.llm.model;

import java.util.function.Consumer;

/**
 * A model call streamed to a consumer. Blocking: returns when the stream ends; providers run on virtual
 * threads, so blocking I/O is cheap. Interrupting the calling thread aborts the stream.
 */
@FunctionalInterface
public interface LlmStream {
    void stream(ChatRequest request, Consumer<LlmEvent> sink);
}
