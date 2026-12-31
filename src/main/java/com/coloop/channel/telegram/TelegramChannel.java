package com.coloop.channel.telegram;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Consumer;

import com.coloop.channel.core.ButtonCallbacks;
import com.coloop.channel.core.ChannelAdapter;
import com.coloop.channel.core.Inbound;
import com.coloop.channel.core.Outbound;
import com.coloop.channel.core.Pairing;
import com.coloop.common.Json;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;

/**
 * Telegram via Bot API long polling (no public URL needed). Chats in {@code allowFrom} are accepted; others get a
 * 6-digit pairing code. Replies are edited in place while streaming (4096-char split); approvals get inline buttons.
 */
@Slf4j
public class TelegramChannel implements ChannelAdapter, Pairing, ButtonCallbacks {
    static final int MAX_LEN = 4096;
    private final String api;
    private final HttpClient http;
    private final int pollTimeout;
    private final boolean poll;
    private final Set<String> allowed = ConcurrentHashMap.newKeySet();
    private final Map<String, String> pendingPairs = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();
    private volatile long offset;
    private volatile Thread poller;
    private volatile Consumer<Inbound> inbound;
    private volatile BiFunction<String, String, String> onCallback;

    public TelegramChannel(String token, List<String> allowFrom, String apiBase) {
        this(token, allowFrom, apiBase, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build(), 30, true);
    }

    public TelegramChannel(String token, List<String> allowFrom, String apiBase, HttpClient http, int pollTimeout,
                           boolean poll) {
        this.api = apiBase.replaceAll("/+$", "") + "/bot" + token;
        this.http = http;
        this.pollTimeout = pollTimeout;
        this.poll = poll;
        if (allowFrom != null) {
            allowFrom.forEach(a -> allowed.add(String.valueOf(a)));
        }
    }

    @Override
    public String name() {
        return "telegram";
    }

    @Override
    public boolean supportsEdit() {
        return true;
    }

    @Override
    public void setOnCallback(BiFunction<String, String, String> callback) {
        this.onCallback = callback;
    }

    @Override
    public Map<String, String> pendingPairs() {
        return pendingPairs;
    }

    @Override
    public Set<String> allowed() {
        return allowed;
    }

    JsonNode call(String method, Map<String, Object> params) throws Exception {
        int timeout = "getUpdates".equals(method) ? pollTimeout + 10 : 15;
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(api + "/" + method))
                .timeout(Duration.ofSeconds(timeout)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(params))).build(), HttpResponse.BodyHandlers.ofString());
        JsonNode data = Json.tree(r.body());
        if (!data.path("ok").asBoolean(false)) {
            throw new IllegalStateException("telegram " + method + ": " + data.path("description").asString(String.valueOf(r.statusCode())));
        }
        return data.path("result");
    }

    @Override
    public void start(Consumer<Inbound> inbound) {
        this.inbound = inbound;
        if (poll) {
            poller = Thread.ofVirtual().name("telegram-poll").start(this::pollLoop);
        }
    }

    @Override
    public void stop() {
        if (poller != null) {
            poller.interrupt();
        }
    }

    private void pollLoop() {
        double backoff = 1.0;
        while (!Thread.currentThread().isInterrupted()) {
            try {
                long started = System.nanoTime();
                Map<String, Object> params = new LinkedHashMap<>();
                params.put("offset", offset);
                params.put("timeout", pollTimeout);
                params.put("allowed_updates", List.of("message", "callback_query"));
                JsonNode updates = call("getUpdates", params);
                backoff = 1.0;
                if (updates.isEmpty() && (System.nanoTime() - started) / 1e9 < 1.0) {
                    Thread.sleep(1000); // server ignored the long-poll timeout: don't spin
                }
                for (JsonNode u : updates) {
                    offset = Math.max(offset, u.path("update_id").asLong() + 1);
                    handleUpdate(u);
                }
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) { // network hiccups: back off and keep polling
                log.warn("telegram poll failed: {}", e.getMessage());
                try {
                    Thread.sleep((long) (backoff * 1000));
                } catch (InterruptedException ie) {
                    return;
                }
                backoff = Math.min(60, backoff * 2);
            }
        }
    }

    public void handleUpdate(JsonNode u) throws Exception {
        JsonNode cq = u.get("callback_query");
        if (cq != null) {
            String chat = cq.path("message").path("chat").path("id").asString("");
            String note = null;
            if (allowed.contains(chat) && onCallback != null) {
                note = onCallback.apply(chat, cq.path("data").asString(""));
            }
            try {
                call("answerCallbackQuery", Map.of("callback_query_id", cq.path("id").asString(""), "text", note == null ? "" : note));
            } catch (Exception ignored) {
                // stale callback
            }
            return;
        }
        JsonNode m = u.path("message");
        String text = m.path("text").asString(null);
        if (text == null || text.isEmpty()) {
            return;
        }
        String chat = m.path("chat").path("id").asString("");
        String sender = m.path("from").path("id").asString(chat);
        if (!allowed.contains(chat)) {
            String code = pendingPairs.entrySet().stream().filter(e -> e.getValue().equals(chat)).map(Map.Entry::getKey)
                    .findFirst().orElse(null);
            if (code == null) {
                code = String.format("%06d", random.nextInt(1_000_000));
                pendingPairs.put(code, chat);
                log.warn("telegram: chat {} wants access; approve with pairing code {}", chat, code);
            }
            send(chat, Outbound.text("这个会话尚未授权。请让 Coloop 的主人在网关上批准配对码：" + code));
            return;
        }
        String ptype = "private".equals(m.path("chat").path("type").asString("")) ? "dm" : "group";
        inbound.accept(new Inbound("telegram", chat, sender, text, ptype, Map.of()));
    }

    @Override
    public String approvePairing(String code) {
        String chat = pendingPairs.remove(code.strip());
        if (chat != null) {
            allowed.add(chat);
        }
        return chat;
    }

    @Override
    public String send(String peerId, Outbound msg) throws Exception {
        if ("typing".equals(msg.getKind())) {
            try {
                call("sendChatAction", Map.of("chat_id", peerId, "action", "typing"));
            } catch (Exception ignored) {
                // cosmetic
            }
            return null;
        }
        String text = msg.getText() == null || msg.getText().isEmpty() ? "…" : msg.getText();
        Map<String, Object> markup = null;
        if (!msg.getButtons().isEmpty()) {
            List<Map<String, String>> row = new ArrayList<>();
            msg.getButtons().forEach(b -> row.add(Map.of("text", b[0], "callback_data", b[1])));
            markup = Map.of("inline_keyboard", List.of(row));
        }
        if ("edit".equals(msg.getKind()) && msg.getMessageId() != null) {
            try {
                call("editMessageText", Map.of("chat_id", peerId, "message_id", Long.parseLong(msg.getMessageId()),
                        "text", text.substring(0, Math.min(MAX_LEN, text.length()))));
            } catch (IllegalStateException ignored) {
                // "message is not modified" etc.
            }
            return msg.getMessageId();
        }
        String first = null;
        for (int i = 0; i < text.length(); i += MAX_LEN) {
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("chat_id", peerId);
            params.put("text", text.substring(i, Math.min(text.length(), i + MAX_LEN)));
            if (markup != null && i + MAX_LEN >= text.length()) {
                params.put("reply_markup", markup);
            }
            JsonNode res = call("sendMessage", params);
            if (first == null) {
                first = res.path("message_id").asString();
            }
        }
        return first;
    }
}
