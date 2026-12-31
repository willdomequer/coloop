package com.coloop.gateway.ws;

import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import com.coloop.common.Json;
import com.coloop.common.Texts;
import com.coloop.gateway.protocol.Connection;
import com.coloop.gateway.protocol.Protocol;
import com.coloop.gateway.protocol.ProtocolException;
import com.coloop.gateway.rpc.RpcDispatcher;
import com.coloop.gateway.service.GatewayService;

import lombok.extern.slf4j.Slf4j;

/**
 * {@code /ws} transport: the first frame must be {@code connect} with the gateway token; every later request runs on
 * its own virtual thread so a slow one ({@code agent.wait}) never blocks the socket. No business logic here.
 */
@Slf4j
public class GatewaySocketHandler extends TextWebSocketHandler {
    static final CloseStatus CLOSE_AUTH = new CloseStatus(4401, "unauthorized");
    static final CloseStatus CLOSE_PROTOCOL = new CloseStatus(4400, "protocol");

    private final GatewayService gw;
    private final RpcDispatcher dispatcher;
    private final String token;
    private final Map<String, WsConnection> conns = new ConcurrentHashMap<>();

    public GatewaySocketHandler(GatewayService gw, RpcDispatcher dispatcher, String token) {
        this.gw = gw;
        this.dispatcher = dispatcher;
        this.token = token;
    }

    static boolean tokenOk(String expected, Object given) {
        return expected != null && !expected.isEmpty() && given instanceof String s
                && MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), s.getBytes(StandardCharsets.UTF_8));
    }

    static final class WsConnection implements Connection {
        final WebSocketSession session;
        final String id = Texts.shortId(10);
        volatile GatewayService.ClientInfo client;

        WsConnection(WebSocketSession session) {
            this.session = session;
        }

        @Override
        public String id() {
            return id;
        }

        @Override
        public void send(Map<String, Object> frame) throws Exception {
            synchronized (this) { // frames from concurrent runs never interleave
                if (session.isOpen()) {
                    session.sendMessage(new TextMessage(Json.write(frame)));
                }
            }
        }
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        conns.put(session.getId(), new WsConnection(session));
    }

    @Override
    @SuppressWarnings("unchecked")
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
        WsConnection conn = conns.get(session.getId());
        Map<String, Object> req;
        try {
            req = Json.readMap(message.getPayload());
            if (!"req".equals(req.get("type")) || !(req.get("method") instanceof String)) {
                throw new IllegalArgumentException();
            }
        } catch (RuntimeException e) {
            conn.send(Protocol.resErr("?", "bad_frame", "expected {type:'req', id, method, params}"));
            if (conn.client == null) {
                session.close(CLOSE_PROTOCOL);
            }
            return;
        }
        String id = String.valueOf(req.getOrDefault("id", "?"));
        String method = (String) req.get("method");
        Map<String, Object> params = req.get("params") instanceof Map<?, ?> p ? (Map<String, Object>) p : Map.of();
        if (conn.client == null) {
            connect(conn, id, method, params);
            return;
        }
        Thread.ofVirtual().name("rpc-" + method).start(() -> {
            try {
                conn.send(Protocol.resOk(id, dispatcher.dispatch(method, params, conn.client)));
            } catch (ProtocolException e) {
                trySend(conn, Protocol.resErr(id, e.getCode(), e.getMessage()));
            } catch (Exception e) {
                log.error("request {} failed", method, e);
                trySend(conn, Protocol.resErr(id, "internal", e.getClass().getSimpleName() + ": " + e.getMessage()));
            }
        });
    }

    private void connect(WsConnection conn, String id, String method, Map<String, Object> params) throws Exception {
        if (!"connect".equals(method)) {
            conn.send(Protocol.resErr(id, "bad_frame", "first frame must be method=connect"));
            conn.session.close(CLOSE_PROTOCOL);
            return;
        }
        if (!tokenOk(token, params.get("token"))) {
            log.warn("rejected connection: bad token");
            conn.send(Protocol.resErr(id, "unauthorized", "invalid gateway token"));
            conn.session.close(CLOSE_AUTH);
            return;
        }
        Object proto = params.getOrDefault("protocol", Protocol.VERSION);
        if (!(proto instanceof Number n && n.intValue() == Protocol.VERSION)) {
            conn.send(Protocol.resErr(id, "protocol_mismatch", "server speaks protocol " + Protocol.VERSION));
            conn.session.close(CLOSE_PROTOCOL);
            return;
        }
        Map<?, ?> info = params.get("client") instanceof Map<?, ?> m ? m : Map.of();
        conn.client = gw.attach(conn, String.valueOf(info.get("name") == null ? "client" : info.get("name")),
                String.valueOf(info.get("version") == null ? "" : info.get("version")));
        Map<String, Object> hello = new java.util.LinkedHashMap<>(gw.hello());
        hello.put("clientId", conn.id);
        conn.send(Protocol.resOk(id, hello));
        gw.announce();
    }

    private static void trySend(WsConnection conn, Map<String, Object> frame) {
        try {
            conn.send(frame);
        } catch (Exception ignored) {
            // socket closed under us
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        WsConnection conn = conns.remove(session.getId());
        if (conn != null && conn.client != null) {
            gw.detach(conn);
        }
    }
}
