package com.coloop.channel.core;

import java.util.Map;

/** 来自外部聊天系统的消息。{@code peerId} 表示会话（chat id、webhook peer）。 */
public record Inbound(String channel, String peerId, String senderId, String text, String peerType,
                      Map<String, Object> raw) {
    public Inbound(String channel, String peerId, String senderId, String text) {
        this(channel, peerId, senderId, text, "dm", Map.of());
    }
}
