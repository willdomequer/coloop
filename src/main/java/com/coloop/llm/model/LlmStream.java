package com.coloop.llm.model;

import java.util.function.Consumer;

/**
 * 以流式方式推送给消费者的一次模型调用。阻塞式：流结束时返回；provider 运行在虚拟线程上，
 * 因此阻塞 I/O 开销很小。中断调用线程即可中止该流。
 */
@FunctionalInterface
public interface LlmStream {
    void stream(ChatRequest request, Consumer<LlmEvent> sink);
}
