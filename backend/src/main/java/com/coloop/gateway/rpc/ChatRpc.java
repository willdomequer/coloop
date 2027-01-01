package com.coloop.gateway.rpc;

import java.util.Map;
import java.util.Set;

import com.coloop.common.Texts;
import com.coloop.gateway.service.GatewayService;

import lombok.RequiredArgsConstructor;

/** 对话类 RPC：health, status, chat.*, sessions.*, agent.wait, approval.*, clarify.respond, config.*, models.list. */
@RequiredArgsConstructor
public class ChatRpc implements RpcHandler {
    private final GatewayService gw;

    @Override
    public Set<String> methods() {
        return Set.of("health", "status", "chat.send", "chat.abort", "chat.flush", "chat.history", "sessions.subscribe",
                "sessions.list", "sessions.create", "sessions.reset", "sessions.delete", "sessions.compact",
                "agent.wait", "approval.respond", "approval.list_pending", "clarify.respond", "config.get",
                "config.set", "models.list");
    }

    @Override
    public Object handle(String method, Map<String, Object> p, GatewayService.ClientInfo client) {
        return switch (method) {
            case "health" -> Map.of("ok", true);
            case "status" -> gw.status();
            case "chat.send" -> gw.chatSend(client, p);
            case "chat.abort" -> gw.chatAbort(p);
            case "chat.flush" -> gw.flushCollect(gw.resolveKey(RpcHandler.str(p.get("sessionKey"))));
            case "chat.history" -> {
                String key = gw.resolveKey(RpcHandler.str(p.get("sessionKey")));
                client.getSubscriptions().add(key);
                yield gw.history(key);
            }
            case "sessions.subscribe" -> {
                String key = gw.resolveKey(RpcHandler.str(p.get("sessionKey")));
                gw.runtime(key, false);
                client.getSubscriptions().add(key);
                yield Map.of("sessionKey", key);
            }
            case "sessions.list" -> Map.of("sessions", gw.listSessions(RpcHandler.intOr(p.get("limit"), 50)));
            case "sessions.create", "sessions.reset" -> {
                String key = Texts.newId();
                gw.runtime(key, true);
                client.getSubscriptions().add(key);
                yield Map.of("sessionKey", key);
            }
            case "sessions.delete" -> {
                gw.deleteSession(gw.resolveKey(RpcHandler.str(p.get("sessionKey"))));
                yield Map.of();
            }
            case "sessions.compact" -> gw.compact(RpcHandler.str(p.get("sessionKey")),
                    p.get("guidance") == null ? null : RpcHandler.str(p.get("guidance")));
            case "agent.wait" -> gw.waitRun(RpcHandler.str(p.get("runId")),
                    p.get("timeoutMs") instanceof Number n ? n.doubleValue() / 1000 : null);
            case "approval.respond" -> {
                gw.respond("approval", RpcHandler.str(p.get("approvalId")), p.get("choice"));
                yield Map.of();
            }
            case "approval.list_pending" -> Map.of("pending", gw.pendingApprovals());
            case "clarify.respond" -> {
                gw.respond("clarify", RpcHandler.str(p.get("clarifyId")), p.get("answer"));
                yield Map.of();
            }
            case "config.get" -> gw.configView();
            case "config.set" -> gw.configSet(p);
            case "models.list" -> Map.of("models", gw.models());
            default -> throw new IllegalStateException(method);
        };
    }
}
