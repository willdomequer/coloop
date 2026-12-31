package com.coloop.channel.wecom;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import com.coloop.channel.core.ChannelAdapter;
import com.coloop.channel.core.Inbound;
import com.coloop.channel.core.Outbound;
import com.coloop.channel.core.Pairing;
import com.coloop.common.Json;
import com.coloop.common.Texts;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 企业微信智能机器人，长连接模式：由 Coloop 主动连接 {@code wss://openws.work.weixin.qq.com}，因此无需公网地址，
 * 也无需消息加解密。{@code aibot_subscribe}（bot_id + secret），每 30 秒一次 {@code ping}；
 * 入站为 {@code aibot_msg_callback} / {@code aibot_event_callback}，出站为 {@code aibot_respond_msg}（stream：完整内容 +
 * finish）和 {@code aibot_send_msg}（主动推送 markdown）；每个请求都会收到一个 req_id 相同的确认帧。
 * 模型的推理过程在 {@code <think>} 块中流式输出，客户端会将其折叠并显示耗时。
 */
@Slf4j
public class WecomChannel implements ChannelAdapter, Pairing {
    public static final String DEFAULT_URL = "wss://openws.work.weixin.qq.com";
    /** 平台限制：每条消息 20480 字节 */
    static final int MAX_BYTES = 20_000;
    /** stream 必须在首次推送后 10 分钟内结束 */
    static double streamTtlS = 9.5 * 60;
    /** 回调的 req_id 在 24 小时内可用于回复 */
    static final double REPLY_TTL_S = 24 * 3600 - 60;
    private static final Pattern MENTION = Pattern.compile("^\\s*@\\S+\\s*");

    public static class WecomException extends RuntimeException {
        @Getter
        private final Object errcode;

        WecomException(Object errcode, Object errmsg) {
            super("wecom errcode=" + errcode + " " + errmsg);
            this.errcode = errcode;
        }
    }

    static final class Stream {
        final String id;
        final String peer;
        final String reqId;
        volatile String content = "";
        volatile String sent;
        volatile Long started;
        volatile long lastPush;
        volatile boolean finished;
        volatile boolean placeholder;
        Thread pump;
        final Object wake = new Object();

        Stream(String id, String peer, String reqId) {
            this.id = id;
            this.peer = peer;
            this.reqId = reqId;
        }

        boolean expired() {
            return started != null && (System.nanoTime() - started) / 1e9 > streamTtlS;
        }
    }

    private final String botId;
    private final String secret;
    private final String url;
    private final Set<String> allowed = ConcurrentHashMap.newKeySet();
    private final Map<String, String> pendingPairs = new ConcurrentHashMap<>();
    private final double editIntervalS;
    private final String welcome;
    private final String thinkingText;
    private final boolean showThinking;
    private final int thinkingTailBytes;
    private final double heartbeatS;
    private final double ackTimeoutS;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    private final SecureRandom random = new SecureRandom();

    @Getter
    private volatile boolean connected;
    /** 另一个连接已用同一机器人订阅：不与之争抢 */
    @Getter
    private volatile boolean kicked;
    /** 凭据错误：重试只会触发订阅频率限制 */
    @Getter
    private volatile String authError = "";
    private volatile Consumer<Inbound> inbound;
    private volatile WebSocket ws;
    private volatile Thread runner;
    private volatile Thread worker;
    private volatile boolean stopping;
    private final LinkedBlockingQueue<Map<String, Object>> frames = new LinkedBlockingQueue<>();
    private final Map<String, CompletableFuture<Map<String, Object>>> acks = new ConcurrentHashMap<>();
    private final Map<String, ReentrantLock> locks = new ConcurrentHashMap<>();
    /** peer →（最近一次回调的 req_id, nanoTime） */
    private final Map<String, Object[]> ctx = new ConcurrentHashMap<>();
    /** 按 id 索引的未结束 stream */
    private final Map<String, Stream> streams = new ConcurrentHashMap<>();
    /** peer → 等待回复的 "thinking…" stream */
    private final Map<String, String> placeholders = new ConcurrentHashMap<>();
    private final Set<String> seen = java.util.Collections.newSetFromMap(new java.util.LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> e) {
            return size() > 1000;
        }
    });
    private final Object sendLock = new Object();

    public WecomChannel(String botId, String secret, List<String> allowFrom, String url, double editIntervalS,
                        String welcome, String thinkingText, boolean showThinking, int thinkingTailBytes,
                        double heartbeatS, double ackTimeoutS) {
        this.botId = botId;
        this.secret = secret;
        this.url = url == null || url.isBlank() ? DEFAULT_URL : url;
        if (allowFrom != null) {
            allowFrom.forEach(a -> allowed.add(String.valueOf(a)));
        }
        this.editIntervalS = editIntervalS;
        this.welcome = welcome == null ? "" : welcome;
        this.thinkingText = thinkingText == null ? "" : thinkingText;
        this.showThinking = showThinking;
        this.thinkingTailBytes = thinkingTailBytes;
        this.heartbeatS = heartbeatS;
        this.ackTimeoutS = ackTimeoutS;
    }

    @Override
    public String name() {
        return "wecom";
    }

    @Override
    public boolean supportsEdit() {
        return true;
    }

    @Override
    public boolean supportsReasoning() {
        return true;
    }

    @Override
    public Map<String, String> pendingPairs() {
        return pendingPairs;
    }

    @Override
    public Set<String> allowed() {
        return allowed;
    }

    @Override
    public String status() {
        if (!authError.isEmpty()) {
            return "auth failed: " + authError;
        }
        if (kicked) {
            return "stopped: this bot connected elsewhere";
        }
        return connected ? "connected" : "connecting";
    }

    static String rid(String prefix) {
        return prefix + "_" + System.currentTimeMillis() + "_" + Texts.shortId(8);
    }

    /** 按字符边界拆分为每块最多 {@code limit} 个 UTF-8 字节。 */
    public static List<String> splitBytes(String text, int limit) {
        List<String> out = new ArrayList<>();
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        int start = 0;
        while (data.length - start > limit) {
            int cut = start + limit;
            while (cut > start && (data[cut] & 0xC0) == 0x80) { // 不拆开多字节字符
                cut--;
            }
            out.add(new String(data, start, cut - start, StandardCharsets.UTF_8));
            start = cut;
        }
        out.add(new String(data, start, data.length - start, StandardCharsets.UTF_8));
        return out;
    }

    /** 消息回调中用户可见的文本；agent 无法读取的类型（image/file/video）返回 null。 */
    @SuppressWarnings("unchecked")
    public static String extractText(Map<String, Object> body, boolean stripMention) {
        String text = one(body);
        if (text == null) {
            return null;
        }
        if (stripMention) {
            text = MENTION.matcher(text).replaceFirst("");
        }
        if (body.get("quote") instanceof Map<?, ?> q) {
            String quoted = one((Map<String, Object>) q);
            if (quoted != null && !quoted.isEmpty()) {
                text = "> " + quoted.replace("\n", "\n> ") + "\n\n" + text;
            }
        }
        return text;
    }

    @SuppressWarnings("unchecked")
    private static String one(Map<String, Object> m) {
        Object t = m.get("msgtype");
        if ("text".equals(t) || "voice".equals(t)) { // voice 到达时已转写为文字
            Object inner = m.get(String.valueOf(t));
            return inner instanceof Map<?, ?> im ? String.valueOf(((Map<String, Object>) im).getOrDefault("content", "")) : "";
        }
        if ("mixed".equals(t)) {
            List<String> parts = new ArrayList<>();
            Object mixed = m.get("mixed");
            Object items = mixed instanceof Map<?, ?> mm ? mm.get("msg_item") : null;
            if (items instanceof List<?> list) {
                for (Object o : list) {
                    if (o instanceof Map<?, ?> it) {
                        if ("text".equals(it.get("msgtype")) && it.get("text") instanceof Map<?, ?> tx) {
                            parts.add(String.valueOf(tx.get("content")));
                        } else if ("image".equals(it.get("msgtype"))) {
                            parts.add("[图片]");
                        }
                    }
                }
            }
            return String.join("\n", parts.stream().filter(p -> !p.isEmpty()).toList());
        }
        return null;
    }

    // ---------------------------------------------------------------- 生命周期
    @Override
    public void start(Consumer<Inbound> inbound) {
        this.inbound = inbound;
        stopping = false;
        worker = Thread.ofVirtual().name("wecom-dispatch").start(this::work);
        runner = Thread.ofVirtual().name("wecom-ws").start(this::run);
    }

    @Override
    public void stop() {
        stopping = true;
        if (runner != null) {
            runner.interrupt();
        }
        if (worker != null) {
            worker.interrupt();
        }
        WebSocket w = ws;
        if (w != null) {
            w.abort();
        }
    }

    /** 等待直到加入成功（或超时）；供测试使用。 */
    public void join(long millis) throws InterruptedException {
        if (runner != null) {
            runner.join(millis);
        }
    }

    private void run() {
        double backoff = 1.0;
        while (!(stopping || kicked || !authError.isEmpty())) {
            long since = System.nanoTime();
            CompletableFuture<Void> closed = new CompletableFuture<>();
            try {
                ws = http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(15))
                        .buildAsync(URI.create(url), new Listener(closed)).get(20, TimeUnit.SECONDS);
                try {
                    request(Map.of("cmd", "aibot_subscribe", "headers", Map.of("req_id", rid("aibot_subscribe")),
                            "body", Map.of("bot_id", botId, "secret", secret)));
                } catch (WecomException e) {
                    authError = e.getMessage();
                    log.error("wecom subscribe rejected ({}); check WECOM_BOT_ID / WECOM_BOT_SECRET", e.getMessage());
                    ws.abort();
                    break;
                }
                log.info("wecom connected");
                connected = true;
                Thread beat = Thread.ofVirtual().start(this::heartbeat);
                try {
                    closed.get();
                } finally {
                    beat.interrupt();
                }
            } catch (InterruptedException e) {
                break;
            } catch (Exception e) { // 网络异常：退避后重连
                log.warn("wecom connection failed: {}", e.getMessage());
            } finally {
                connected = false;
                WebSocket w = ws;
                ws = null;
                if (w != null) {
                    w.abort();
                }
                failPending();
            }
            if (stopping || kicked || !authError.isEmpty()) {
                break;
            }
            if ((System.nanoTime() - since) / 1e9 > 60) {
                backoff = 1.0;
            }
            try {
                Thread.sleep((long) (backoff * 1000));
            } catch (InterruptedException e) {
                break;
            }
            backoff = Math.min(60, backoff * 2);
        }
    }

    final class Listener implements WebSocket.Listener {
        private final StringBuilder buf = new StringBuilder();
        private final CompletableFuture<Void> closed;

        Listener(CompletableFuture<Void> closed) {
            this.closed = closed;
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            buf.append(data);
            if (last) {
                String raw = buf.toString();
                buf.setLength(0);
                onFrame(raw);
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            closed.complete(null);
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            closed.complete(null);
        }
    }

    @SuppressWarnings("unchecked")
    void onFrame(String raw) {
        Map<String, Object> frame;
        try {
            frame = Json.readMap(raw);
        } catch (RuntimeException e) {
            return;
        }
        Object cmd = frame.get("cmd");
        if ("aibot_msg_callback".equals(cmd) || "aibot_event_callback".equals(cmd)) {
            frames.add(frame); // 在读取线程之外处理，使处理器可以等待确认帧
            return;
        }
        Object headers = frame.get("headers");
        String rid = headers instanceof Map<?, ?> h ? String.valueOf(((Map<String, Object>) h).getOrDefault("req_id", "")) : "";
        CompletableFuture<Map<String, Object>> f = acks.remove(rid);
        if (f != null) {
            f.complete(frame);
        }
    }

    private void heartbeat() {
        int missed = 0;
        while (!Thread.currentThread().isInterrupted()) {
            try {
                Thread.sleep((long) (heartbeatS * 1000));
            } catch (InterruptedException e) {
                return;
            }
            try {
                request(Map.of("cmd", "ping", "headers", Map.of("req_id", rid("ping"))));
                missed = 0;
            } catch (Exception e) {
                if (++missed >= 2) {
                    log.warn("wecom heartbeat lost; reconnecting");
                    WebSocket w = ws;
                    if (w != null) {
                        w.abort();
                    }
                    return;
                }
            }
        }
    }

    private void failPending() {
        acks.values().forEach(f -> f.completeExceptionally(new IllegalStateException("wecom connection closed")));
        acks.clear();
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> request(Map<String, Object> frame) throws Exception {
        WebSocket w = ws;
        if (w == null) {
            throw new IllegalStateException("wecom: not connected");
        }
        String rid = String.valueOf(((Map<String, Object>) frame.get("headers")).get("req_id"));
        CompletableFuture<Map<String, Object>> f = new CompletableFuture<>();
        acks.put(rid, f);
        try {
            synchronized (sendLock) { // JDK WebSocket 同一时间只允许一个未完成的发送
                w.sendText(Json.write(frame), true).get(10, TimeUnit.SECONDS);
            }
            Map<String, Object> ack;
            try {
                ack = f.get((long) (ackTimeoutS * 1000), TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                throw new IllegalStateException("wecom ack timeout for " + frame.get("cmd"));
            }
            Object code = ack.getOrDefault("errcode", 0);
            if (!(code instanceof Number n && n.intValue() == 0)) {
                throw new WecomException(code, ack.get("errmsg"));
            }
            return ack;
        } finally {
            acks.remove(rid, f);
        }
    }

    /** 确认帧仅按 req_id 匹配，因此对同一回调的回复需逐条发送。 */
    private void reply(String reqId, Map<String, Object> body, String cmd) throws Exception {
        ReentrantLock lock = locks.computeIfAbsent(reqId, k -> new ReentrantLock());
        lock.lock();
        try {
            request(Map.of("cmd", cmd, "headers", Map.of("req_id", reqId), "body", body));
        } finally {
            lock.unlock();
        }
    }

    // ---------------------------------------------------------------- 入站
    private void work() {
        while (!stopping) {
            Map<String, Object> frame;
            try {
                frame = frames.take();
            } catch (InterruptedException e) {
                return;
            }
            try {
                dispatch(frame);
            } catch (Exception e) {
                log.warn("wecom: failed to handle {}: {}", frame.get("cmd"), e.getMessage());
            }
        }
    }

    @SuppressWarnings("unchecked")
    void dispatch(Map<String, Object> frame) throws Exception {
        Map<String, Object> body = frame.get("body") instanceof Map<?, ?> b ? (Map<String, Object>) b : Map.of();
        Map<String, Object> headers = frame.get("headers") instanceof Map<?, ?> h ? (Map<String, Object>) h : Map.of();
        String rid = String.valueOf(headers.getOrDefault("req_id", ""));
        if ("aibot_event_callback".equals(frame.get("cmd"))) {
            Object etype = body.get("event") instanceof Map<?, ?> ev ? ev.get("eventtype") : null;
            if ("disconnected_event".equals(etype)) {
                kicked = true;
                log.error("wecom: another connection subscribed with this bot; this one stops (restart to take over)");
            } else if ("enter_chat".equals(etype) && !welcome.isEmpty()) {
                try {
                    reply(rid, Map.of("msgtype", "text", "text", Map.of("content", welcome)), "aibot_respond_welcome_msg");
                } catch (Exception ignored) {
                    // 欢迎语尽力而为（5 秒窗口）
                }
            }
            return;
        }
        String msgid = String.valueOf(body.getOrDefault("msgid", ""));
        if (!msgid.isEmpty()) {
            synchronized (seen) {
                if (!seen.add(msgid)) { // 平台可能重复投递同一回调
                    return;
                }
            }
        }
        Object from = body.get("from");
        String sender = from instanceof Map<?, ?> f ? String.valueOf(((Map<String, Object>) f).getOrDefault("userid", "")) : "";
        boolean group = "group".equals(body.get("chattype"));
        String peer = group ? String.valueOf(body.getOrDefault("chatid", sender)) : sender;
        if (peer.isEmpty()) {
            return;
        }
        ctx.put(peer, new Object[]{rid, System.nanoTime()});
        prune();
        if (!allowed.contains("*") && !allowed.contains(sender)) {
            String code = pendingPairs.entrySet().stream().filter(e -> e.getValue().equals(sender)).map(Map.Entry::getKey)
                    .findFirst().orElse(null);
            if (code == null) {
                code = String.format("%06d", random.nextInt(1_000_000));
                pendingPairs.put(code, sender);
                log.warn("wecom: user {} wants access; approve with `coloop channels pair {} --channel wecom`", sender, code);
            }
            newMessage(peer, "你还没有使用权限。请让 Coloop 的主人在网关上批准配对码：" + code, true, "", 0);
            return;
        }
        String text = extractText(body, group);
        if (text == null) {
            newMessage(peer, "暂时只支持文字和语音消息。", true, "", 0);
            return;
        }
        if (text.isBlank()) {
            return;
        }
        inbound.accept(new Inbound("wecom", peer, sender, text, group ? "group" : "dm", body));
    }

    @Override
    public String approvePairing(String code) {
        String uid = pendingPairs.remove(code.strip());
        if (uid != null) {
            allowed.add(uid);
        }
        return uid;
    }

    private void prune() {
        long now = System.nanoTime();
        ctx.entrySet().removeIf(e -> (now - (long) e.getValue()[1]) / 1e9 > REPLY_TTL_S);
        if (locks.size() > 1000) {
            Set<String> live = ConcurrentHashMap.newKeySet();
            ctx.values().forEach(v -> live.add((String) v[0]));
            streams.values().forEach(s -> live.add(s.reqId));
            locks.entrySet().removeIf(e -> !live.contains(e.getKey()) && !e.getValue().isLocked());
        }
    }

    // ---------------------------------------------------------------- 出站
    String liveReq(String peer) {
        Object[] c = ctx.get(peer);
        return c != null && (System.nanoTime() - (long) c[1]) / 1e9 < REPLY_TTL_S ? (String) c[0] : null;
    }

    @Override
    public String send(String peerId, Outbound msg) throws Exception {
        switch (msg.getKind()) {
            case "typing" -> {
                typing(peerId);
                return null;
            }
            case "final" -> { // 主动投递（cron）：不关联任何用户消息
                pushMarkdown(peerId, msg.getText());
                return null;
            }
            default -> {
            }
        }
        if ("edit".equals(msg.getKind()) && msg.getMessageId() != null) {
            Stream st = streams.get(msg.getMessageId());
            if (st == null) { // 已结束（或已过期）：只有最终版本值得发一条新消息
                return msg.isDone() ? newMessage(peerId, msg.getText(), true, msg.getReasoning(), msg.getReasoningMs())
                        : msg.getMessageId();
            }
            return update(st, msg.getText(), msg.isDone(), msg.getReasoning(), msg.getReasoningMs());
        }
        String sid = placeholders.remove(peerId);
        Stream st = sid != null ? streams.get(sid) : null;
        if (st != null) { // 复用 "thinking…" 气泡
            st.placeholder = false;
            return update(st, msg.getText(), msg.isDone(), msg.getReasoning(), msg.getReasoningMs());
        }
        return newMessage(peerId, msg.getText(), msg.isDone(), msg.getReasoning(), msg.getReasoningMs());
    }

    private void typing(String peer) {
        if (thinkingText.isEmpty() || streams.values().stream().anyMatch(s -> s.peer.equals(peer))) {
            return; // 该聊天已有回复显示在屏幕上
        }
        String rid = liveReq(peer);
        if (rid == null) {
            return;
        }
        Stream st = make(peer, rid);
        st.placeholder = true;
        placeholders.put(peer, st.id);
        st.content = render("", "", thinkingText, 0, false);
        try {
            push(st, st.content, false);
        } catch (Exception e) {
            log.debug("wecom typing failed: {}", e.getMessage());
            drop(st);
        }
    }

    private Stream make(String peer, String reqId) {
        Stream st = new Stream(rid("stream"), peer, reqId);
        streams.put(st.id, st);
        return st;
    }

    private void drop(Stream st) {
        st.finished = true;
        synchronized (st.wake) {
            st.wake.notifyAll();
        }
        streams.remove(st.id);
        placeholders.remove(st.peer, st.id);
    }

    /** stream 内容：折叠的 {@code <think>} 块（推理过程的最近末尾部分），后接答案。 */
    public String render(String text, String reasoning, String status, long reasoningMs, boolean done) {
        String t = text == null ? "" : text;
        String r = reasoning == null ? "" : reasoning;
        if (!(showThinking && !r.isEmpty())) {
            return t.isEmpty() ? status : t;
        }
        String tail = r.length() > thinkingTailBytes ? r.substring(r.length() - thinkingTailBytes) : r;
        tail = tail.stripLeading();
        String think;
        String body;
        if (done) {
            double secs = Math.max(reasoningMs / 1000.0, 0.1);
            think = tail + "\n\n已完成思考，用时 " + String.format("%.1f", secs) + " 秒";
            body = t.isEmpty() ? status : t;
        } else {
            think = status.isEmpty() ? tail : tail + "\n\n" + status;
            body = t;
        }
        return "<think>" + think + "</think>" + (body.isEmpty() ? "" : "\n\n" + body);
    }

    private String newMessage(String peer, String text, boolean done, String reasoning, long reasoningMs) throws Exception {
        String rid = liveReq(peer);
        if (rid == null) { // 最近 24 小时内无人发言：只能主动推送
            if (done) {
                pushMarkdown(peer, render("", "", text, 0, true));
            }
            return null;
        }
        return update(make(peer, rid), text, done, reasoning, reasoningMs);
    }

    private String update(Stream st, String text, boolean done, String reasoning, long reasoningMs) throws Exception {
        boolean thinkingNow = !done && (text == null || text.isBlank()); // 尚无答案：保持状态可见
        String content = render(text, reasoning, thinkingNow ? thinkingText : "", reasoningMs, done);
        st.content = content;
        if (st.expired()) { // 平台已将其关闭；最终文本改发一条新消息
            drop(st);
            if (done) {
                newMessage(st.peer, text, true, reasoning, reasoningMs);
            }
            return st.id;
        }
        if (!done) {
            synchronized (st) {
                if (st.pump == null || !st.pump.isAlive()) {
                    st.pump = Thread.ofVirtual().start(() -> pump(st));
                }
            }
            return st.id;
        }
        st.finished = true;
        synchronized (st.wake) {
            st.wake.notifyAll();
        }
        Thread p = st.pump;
        if (p != null) {
            p.join(10_000);
        }
        try {
            List<String> chunks = splitBytes(content, MAX_BYTES);
            push(st, chunks.getFirst(), true);
            for (String extra : chunks.subList(1, chunks.size())) {
                push(new Stream(rid("stream"), st.peer, st.reqId), extra, true);
            }
        } catch (WecomException e) { // 例如 stream 在服务端超时：退回为主动推送
            log.warn("wecom stream reply failed ({}); pushing instead", e.getMessage());
            pushMarkdown(st.peer, content);
        } finally {
            drop(st);
        }
        return st.id;
    }

    /** 推送未结束 stream 的最新内容，每个 {@code editIntervalS} 最多一次。 */
    private void pump(Stream st) {
        while (!st.finished) {
            long waitMs = (long) ((st.lastPush / 1e6) + editIntervalS * 1000 - System.nanoTime() / 1e6);
            if (st.lastPush != 0 && waitMs > 0) {
                synchronized (st.wake) {
                    try {
                        st.wake.wait(waitMs);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                continue;
            }
            String c = st.content;
            if (c.equals(st.sent) || st.expired()) {
                return;
            }
            try {
                push(st, splitBytes(c, MAX_BYTES).getFirst(), false);
            } catch (Exception e) { // 最终更新时会重试
                log.debug("wecom stream refresh failed: {}", e.getMessage());
                return;
            }
        }
    }

    private void push(Stream st, String content, boolean finish) throws Exception {
        st.lastPush = System.nanoTime();
        if (st.started == null) {
            st.started = st.lastPush;
        }
        Map<String, Object> stream = new LinkedHashMap<>();
        stream.put("id", st.id);
        stream.put("finish", finish);
        stream.put("content", content);
        reply(st.reqId, Map.of("msgtype", "stream", "stream", stream), "aibot_respond_msg");
        st.sent = content;
    }

    private void pushMarkdown(String peer, String text) throws Exception {
        for (String chunk : splitBytes(text, MAX_BYTES)) {
            request(Map.of("cmd", "aibot_send_msg", "headers", Map.of("req_id", rid("aibot_send_msg")),
                    "body", Map.of("chatid", peer, "msgtype", "markdown", "markdown", Map.of("content", chunk))));
        }
    }
}
