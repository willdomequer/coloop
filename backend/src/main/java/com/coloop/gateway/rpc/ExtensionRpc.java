package com.coloop.gateway.rpc;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;

import com.coloop.channel.core.ChannelAdapter;
import com.coloop.channel.core.ChannelRouter;
import com.coloop.channel.core.Pairing;
import com.coloop.common.Json;
import com.coloop.gateway.protocol.ProtocolException;
import com.coloop.gateway.service.GatewayService;
import com.coloop.plugin.PluginService;

/** 扩展类 RPC：plugins.list, channels.list, channels.pair. */
public class ExtensionRpc implements RpcHandler {
    private final PluginService plugins;
    private final Supplier<ChannelRouter> channels;

    public ExtensionRpc(PluginService plugins, Supplier<ChannelRouter> channels) {
        this.plugins = plugins;
        this.channels = channels;
    }

    @Override
    public Set<String> methods() {
        return Set.of("plugins.list", "channels.list", "channels.pair");
    }

    @Override
    public Object handle(String method, Map<String, Object> p, GatewayService.ClientInfo client) {
        ChannelRouter router = channels.get();
        switch (method) {
            case "plugins.list" -> {
                List<Object> list = plugins == null ? List.of()
                        : plugins.getPlugins().stream().map(i -> (Object) Json.convert(i, Map.class)).toList();
                List<String> errors = plugins == null ? List.of() : plugins.getHooks().errors();
                return Map.of("plugins", list, "hookErrors", errors.subList(Math.max(0, errors.size() - 20), errors.size()));
            }
            case "channels.list" -> {
                List<Map<String, Object>> out = new ArrayList<>();
                if (router != null) {
                    for (var e : router.getAdapters().entrySet()) {
                        ChannelAdapter a = e.getValue();
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("name", e.getKey());
                        row.put("edit", a.supportsEdit());
                        if (a.status() != null) {
                            row.put("status", a.status());
                        }
                        if (a instanceof Pairing pa) {
                            List<Map<String, String>> pend = new ArrayList<>();
                            pa.pendingPairs().forEach((c, chat) -> pend.add(Map.of("code", c, "chat", chat)));
                            row.put("pendingPairs", pend);
                            row.put("allowed", new ArrayList<>(new TreeSet<>(pa.allowed())));
                        }
                        out.add(row);
                    }
                }
                return Map.of("channels", out);
            }
            case "channels.pair" -> {
                String name = RpcHandler.str(p.getOrDefault("channel", "telegram"));
                ChannelAdapter a = router != null ? router.getAdapters().get(name.isEmpty() ? "telegram" : name) : null;
                if (!(a instanceof Pairing pa)) {
                    throw new ProtocolException("not_found", "channel does not support pairing");
                }
                String chat = pa.approvePairing(RpcHandler.str(p.get("code")));
                if (chat == null) {
                    throw new ProtocolException("not_found", "unknown pairing code");
                }
                return Map.of("approved", chat);
            }
            default -> throw new IllegalStateException(method);
        }
    }
}
