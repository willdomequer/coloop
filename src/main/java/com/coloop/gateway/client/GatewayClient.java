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
 * 最小化的 gateway 客户端（协议 v1），供远程 CLI 和测试使用。事件处理器运行在独立的虚拟线程上，
 * 因此处理器可以调用 {@link #request}（例如答复审批）而不会卡住读取线程。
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

    @Getter
    private final String url;
    private final String token;
    private final String name;
    private WebSocket ws;
    private final Map<String, CompletableFuture<Map<String, Object>>> pending = new ConcurrentHashMap<>();
    private final AtomicLong seq = new AtomicLong();
    /** 最近的事件帧（有界），供轮询调用方和测试使用 */
    @Getter
    private final LinkedBlockingQueue<Map<String, Object>> events = new LinkedBlockingQueue<>();
    private final List<Consumer<Map<String, Object>>> handlers = new CopyOnWriteArrayList<>();
    /** 处理器在同一线程上按到达顺序执行（流式 delta 不能乱序） */
    private final LinkedBlockingQueue<Map<String, Object>> inbox = new LinkedBlockingQueue<>();
    private Thread dispatcher;
    /** 连接断开时完成 */
    @Getter
    private final CompletableFuture<Void> closed = new CompletableFuture<>();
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
        dispatcher = Thread.ofVirtual().name("gateway-client-events").start(this::deliver);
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
            while (events.size() > 1000) {
                events.poll();
            }
            inbox.add(frame);
        }
    }

    private void deliver() {
        while (true) {
            Map<String, Object> frame;
            try {
                frame = inbox.take();
            } catch (InterruptedException e) {
                return;
            }
            for (var h : handlers) {
                try {
                    h.accept(frame);
                } catch (RuntimeException ignored) {
                    // 某个处理器失败不能中断事件分发
                }
            }
        }
    }

    public boolean isClosed() {
        return closed.isDone();
    }

    private void fail(String code) {
        RpcException e = new RpcException(code, "connection closed");
        pending.values().forEach(f -> f.completeExceptionally(e));
        closed.complete(null);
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
                    // 格式错误的帧
                }
                buf.setLength(0);
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            fail(statusCode == 4401 ? "unauthorized" : "closed");
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            fail("closed");
        }
    }

    @Override
    public void close() {
        if (ws != null) {
            ws.abort();
        }
        if (dispatcher != null) {
            dispatcher.interrupt();
        }
        closed.complete(null);
    }
}
