package com.coloop.channel.core;

import java.util.Map;

/** A message from an external chat system. {@code peerId} is the conversation (chat id, webhook peer). */
public record Inbound(String channel, String peerId, String senderId, String text, String peerType,
                      Map<String, Object> raw) {
    public Inbound(String channel, String peerId, String senderId, String text) {
        this(channel, peerId, senderId, text, "dm", Map.of());
    }
}
