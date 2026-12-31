package com.coloop.gateway.rpc;

import java.util.Map;

import com.coloop.gateway.service.GatewayService;

/** 一组协议方法。处理器承载逻辑；WebSocket 层只负责把帧路由给它们。 */
public interface RpcHandler {
    /** 该处理器负责的方法名 */
    java.util.Set<String> methods();

    Object handle(String method, Map<String, Object> params, GatewayService.ClientInfo client) throws Exception;

    static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    static int intOr(Object o, int def) {
        if (o instanceof Number n) {
            return n.intValue();
        }
        try {
            return o == null ? def : Integer.parseInt(String.valueOf(o));
        } catch (NumberFormatException e) {
            return def;
        }
    }
}
