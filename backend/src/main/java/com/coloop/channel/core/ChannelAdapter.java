package com.coloop.channel.core;

import java.util.function.Consumer;

/**
 * 将外部聊天系统桥接到 gateway。adapter 把平台消息转换为 {@link Inbound} 并交给 {@code inbound}；
 * 回复通过 {@link #send} 返回。支持原地编辑消息的 adapter 会收到 {@code kind="edit"} 更新（由 router 节流）；
 * 其他 adapter 只收到最终文本。
 */
public interface ChannelAdapter {
    String name();

    default boolean supportsEdit() {
        return false;
    }

    /** 流式输出时展示 {@link Outbound#getReasoning()}，完成后折叠并显示耗时。 */
    default boolean supportsReasoning() {
        return false;
    }

    void start(Consumer<Inbound> inbound) throws Exception;

    void stop();

    /** 投递一条消息；可用时返回平台消息 id。 */
    String send(String peerId, Outbound msg) throws Exception;

    /** 人类可读的连接状态，或 null。 */
    default String status() {
        return null;
    }
}
