package com.coloop.gateway.rpc;

import java.util.Map;

import com.coloop.gateway.service.GatewayService;

/** A group of protocol methods. Handlers hold the logic; the WebSocket layer only routes frames to them. */
public interface RpcHandler {
    /** method names served by this handler */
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
