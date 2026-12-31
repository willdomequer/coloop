package com.coloop.channel.core;

import java.util.List;

import lombok.Builder;
import lombok.Value;

/**
 * A message to an external chat. {@code kind}: text | edit | typing | final. {@code done}: last update of this
 * message. {@code reasoning}: the model's thinking (shown by adapters that support it).
 */
@Value
@Builder(toBuilder = true)
public class Outbound {
    String text;
    @Builder.Default
    String kind = "text";
    /** for edits */
    String messageId;
    /** (label, callback data) */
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
