package com.coloop.channel.webhook;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.coloop.channel.core.ChannelAdapter;
import com.coloop.channel.core.Inbound;
import com.coloop.channel.core.Outbound;
import com.coloop.common.Json;

/**
 * Webhook channel: inbound {@code POST /api/channels/webhook} (HMAC-signed), outbound POST to a URL. Header
 * {@code X-Coloop-Signature: sha256=<hex>} = HMAC-SHA256(secret, raw body). Inbound body
 * {@code {"peer_id", "sender_id", "text"}}; outbound {@code {"peer_id", "text", "kind", "ts"}}, signed the same way.
 * Replies are sent once, when the run ends.
 */
public class WebhookChannel implements ChannelAdapter {
    public static final String SIG_HEADER = "X-Coloop-Signature";

    public record HttpResult(int status, Map<String, Object> body) {
    }

    private final String secret;
    private final String outboundUrl;
    private final Map<String, String> targets;
    private final HttpClient http;
    private volatile Consumer<Inbound> inbound;

    public WebhookChannel(String secret, String outboundUrl, Map<String, String> targets) {
        this(secret, outboundUrl, targets, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build());
    }

    public WebhookChannel(String secret, String outboundUrl, Map<String, String> targets, HttpClient http) {
        this.secret = secret;
        this.outboundUrl = outboundUrl == null ? "" : outboundUrl;
        this.targets = targets == null ? Map.of() : Map.copyOf(targets);
        this.http = http;
    }

    public static String sign(String secret, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** An empty secret never authenticates. */
    public static boolean verify(String secret, byte[] body, String header) {
        if (secret == null || secret.isEmpty() || header == null || header.isEmpty()) {
            return false;
        }
        return MessageDigest.isEqual(sign(secret, body).getBytes(StandardCharsets.UTF_8),
                header.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public String name() {
        return "webhook";
    }

    @Override
    public void start(Consumer<Inbound> inbound) {
        this.inbound = inbound;
    }

    @Override
    public void stop() {
        inbound = null;
    }

    /** Called by the gateway's HTTP endpoint. */
    public HttpResult handleHttp(byte[] body, String signature) {
        if (!verify(secret, body, signature)) {
            return new HttpResult(401, Map.of("error", "bad signature"));
        }
        Map<String, Object> data;
        String text;
        try {
            data = Json.readMap(new String(body, StandardCharsets.UTF_8));
            text = String.valueOf(data.get("text")).strip();
            if (data.get("text") == null) {
                throw new IllegalArgumentException();
            }
        } catch (RuntimeException e) {
            return new HttpResult(400, Map.of("error", "body must be JSON with peer_id, text"));
        }
        if (text.isEmpty()) {
            return new HttpResult(400, Map.of("error", "empty text"));
        }
        Object p = data.get("peer_id");
        String peer = p == null || String.valueOf(p).isEmpty() ? "default" : String.valueOf(p);
        Object s = data.get("sender_id");
        Consumer<Inbound> in = inbound;
        if (in == null) {
            return new HttpResult(503, Map.of("error", "channel not started"));
        }
        in.accept(new Inbound("webhook", peer, s == null ? peer : String.valueOf(s), text, "dm", data));
        return new HttpResult(202, Map.of("accepted", true, "peer_id", peer));
    }

    @Override
    public String send(String peerId, Outbound msg) throws Exception {
        if ("typing".equals(msg.getKind()) || "edit".equals(msg.getKind())) {
            return null; // webhook replies only once
        }
        String url = targets.getOrDefault(peerId, outboundUrl);
        if (url == null || url.isEmpty()) {
            throw new IllegalStateException("no outbound URL for webhook peer '" + peerId + "'");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("peer_id", peerId);
        payload.put("text", msg.getText());
        payload.put("kind", msg.getKind());
        payload.put("ts", System.currentTimeMillis() / 1000);
        byte[] body = Json.write(payload).getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json").header(SIG_HEADER, sign(secret, body))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(), HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() >= 400) {
            throw new IllegalStateException("webhook POST " + url + " → HTTP " + r.statusCode());
        }
        return null;
    }
}
