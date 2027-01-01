package com.coloop.gateway.protocol;

import java.util.Map;

/** 任何能接收帧的对象：WebSocket、channel router、测试替身。 */
public interface Connection {
    String id();

    void send(Map<String, Object> frame) throws Exception;
}
