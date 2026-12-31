package com.coloop.gateway.rpc;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.coloop.gateway.protocol.ProtocolException;
import com.coloop.gateway.service.GatewayService;

/** Routes a method name to the handler that serves it. */
public class RpcDispatcher {
    private final Map<String, RpcHandler> byMethod = new HashMap<>();

    public RpcDispatcher(List<RpcHandler> handlers) {
        for (RpcHandler h : handlers) {
            h.methods().forEach(m -> byMethod.put(m, h));
        }
    }

    public Object dispatch(String method, Map<String, Object> params, GatewayService.ClientInfo client) throws Exception {
        RpcHandler h = byMethod.get(method);
        if (h == null) {
            throw new ProtocolException("unknown_method", "unknown method '" + method + "'");
        }
        return h.handle(method, params == null ? Map.of() : params, client);
    }

    public java.util.Set<String> methods() {
        return byMethod.keySet();
    }
}
