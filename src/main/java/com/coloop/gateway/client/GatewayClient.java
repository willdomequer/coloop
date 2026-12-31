package com.coloop.gateway.client;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import com.coloop.common.ColoopHome;
import com.coloop.common.Json;
import com.coloop.gateway.protocol.Protocol;

import lombok.Getter;

/**
 * Minimal gateway client (protocol v1) used by the remote CLI and tests. Event handlers run on their own virtual
 * threads, so a handler may call {@link #request} (e.g. to answer an approval) without stalling the reader.
 */
public class GatewayClient implements AutoCloseable {
    public static class RpcException extends RuntimeException {
        @Getter
        private final String code;

        RpcException(String code, String message) {
            super(code + ": " + message);
            this.code = code;
        }
    }

    private final String url;
    private final String token;
    private final String name;
    private WebSocket ws;
    private final Map<String, CompletableFuture<Map<String, Object>>> pending = new ConcurrentHashMap<>();
    private final AtomicLong seq = new AtomicLong();
    @Getter
    private final LinkedBlockingQueue<Map<String, Object>> events = new LinkedBlockingQueue<>();
    private final List<Consumer<Map<String, Object>>> handlers = new CopyOnWriteArrayList<>();
    @Getter
    private Map<String, Object> hello;
    private final Object sendLock = new Object();

    public GatewayClient(String url, String token, String name) {
        this.url = url;
        this.token = token;
        this.name = name;
    }

    public static String wsUrl(String host, int port) {
        return "ws://" + host + ":" + port + "/ws";
    }

    public void onEvent(Consumer<Map<String, Object>> h) {
        handlers.add(h);
    }

    public Map<String, Object> connect() throws Exception {
        ws = HttpClient.newHttpClient().newWebSocketBuilder().connectTimeout(Duration.ofSeconds(10))
                .buildAsync(URI.create(url), new Listener()).get(15, TimeUnit.SECONDS);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("token", token);
        params.put("client", Map.of("name", name, "version", ColoopHome.VERSION));
        params.put("protocol", Protocol.VERSION);
        hello = request("connect", params, 15);
        return hello;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> request(String method, Map<String, Object> params, double timeoutS) throws Exception {
        String id = "r" + seq.incrementAndGet();
        CompletableFuture<Map<String, Object>> f = new CompletableFuture<>();
        pending.put(id, f);
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "req");
        frame.put("id", id);
        frame.put("method", method);
        frame.put("params", params == null ? Map.of() : params);
        synchronized (sendLock) {
            ws.sendText(Json.write(frame), true).get(10, TimeUnit.SECONDS);
        }
        Map<String, Object> res;
        try {
            res = f.get((long) (timeoutS * 1000), TimeUnit.MILLISECONDS);
        } finally {
            pending.remove(id);
        }
        if (!Boolean.TRUE.equals(res.get("ok"))) {
            Map<String, Object> err = (Map<String, Object>) res.getOrDefault("error", Map.of());
            throw new RpcException(String.valueOf(err.get("code")), String.valueOf(err.get("message")));
        }
        return res.get("payload") instanceof Map<?, ?> p ? (Map<String, Object>) p : Map.of();
    }

    public Map<String, Object> request(String method, Map<String, Object> params) throws Exception {
        return request(method, params, 30);
    }

    private void dispatch(Map<String, Object> frame) {
        if ("res".equals(frame.get("type"))) {
            CompletableFuture<Map<String, Object>> f = pending.get(String.valueOf(frame.get("id")));
            if (f != null) {
                f.complete(frame);
            }
        } else if ("event".equals(frame.get("type"))) {
            events.add(frame);
            for (var h : handlers) {
                Thread.ofVirtual().start(() -> h.accept(frame));
            }
        }
    }

    final class Listener implements WebSocket.Listener {
        private final StringBuilder buf = new StringBuilder();

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            buf.append(data);
            if (last) {
                try {
                    dispatch(Json.readMap(buf.toString()));
                } catch (RuntimeException ignored) {
                    // malformed frame
                }
                buf.setLength(0);
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            RpcException e = new RpcException(statusCode == 4401 ? "unauthorized" : "closed", "connection closed");
            pending.values().forEach(f -> f.completeExceptionally(e));
            return null;
        }
    }

    @Override
    public void close() {
        if (ws != null) {
            ws.abort();
        }
    }
}
