package com.coloop.channel.core;

import java.util.List;

import lombok.Builder;
import lombok.Value;

/**
 * 发往外部聊天的消息。{@code kind}：text | edit | typing | final。{@code done}：该消息的最后一次更新。
 * {@code reasoning}：模型的思考过程（由支持的 adapter 展示）。
 */
@Value
@Builder(toBuilder = true)
public class Outbound {
    String text;
    @Builder.Default
    String kind = "text";
    /** 用于编辑 */
    String messageId;
    /** (label, 回调数据) */
    @Builder.Default
    List<String[]> buttons = List.of();
    boolean done;
    @Builder.Default
    String reasoning = "";
    long reasoningMs;

    public static Outbound text(String text) {
        return Outbound.builder().text(text).build();
    }

    public static Outbound fin(String text) {
        return Outbound.builder().text(text).kind("final").done(true).build();
    }
}
