package com.coloop.channel.core;

import java.util.function.Consumer;

/**
 * Bridges an external chat system to the gateway. An adapter turns platform messages into {@link Inbound} and
 * passes them to {@code inbound}; replies come back through {@link #send}. Adapters that edit a message in place
 * receive {@code kind="edit"} updates (throttled by the router); others only get the final text.
 */
public interface ChannelAdapter {
    String name();

    default boolean supportsEdit() {
        return false;
    }

    /** Shows {@link Outbound#getReasoning()} while streaming, folded with the elapsed time when done. */
    default boolean supportsReasoning() {
        return false;
    }

    void start(Consumer<Inbound> inbound) throws Exception;

    void stop();

    /** Deliver a message; returns the platform message id when available. */
    String send(String peerId, Outbound msg) throws Exception;

    /** Human-readable connection state, or null. */
    default String status() {
        return null;
    }
}
