package com.coloop.gateway.protocol;

import java.util.Map;

/** Anything that can receive frames: a WebSocket, the channel router, a test double. */
public interface Connection {
    String id();

    void send(Map<String, Object> frame) throws Exception;
}
