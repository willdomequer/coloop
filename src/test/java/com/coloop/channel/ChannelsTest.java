package com.coloop.channel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.coloop.agent.Loops;
import com.coloop.agent.service.AgentLoop;
import com.coloop.channel.core.ChannelAdapter;
import com.coloop.channel.core.ChannelRouter;
import com.coloop.channel.core.Outbound;
import com.coloop.channel.telegram.TelegramChannel;
import com.coloop.channel.webhook.WebhookChannel;
import com.coloop.common.Json;
import com.coloop.gateway.TestConn;
import com.coloop.gateway.service.GatewayService;
import com.coloop.llm.model.LlmEvent;
import com.coloop.llm.provider.FakeProvider;
import com.sun.net.httpserver.HttpServer;

class ChannelsTest {
    static final String SECRET = "s3cret";

    @TempDir
    Path ws;
    FakeHttp http;
    ChannelRouter router;

    /** Local HTTP endpoint: records (path, JSON body, signature header) and answers via {@code reply}. */
    static final class FakeHttp {
        record Req(String path, Map<String, Object> body, String sig) {
        }

        final HttpServer server;
        final List<Req> requests = new CopyOnWriteArrayList<>();
        volatile BiFunction<String, Map<String, Object>, Object> reply = (p, b) -> Map.of("ok", true);

        FakeHttp() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", ex -> {
                byte[] in = ex.getRequestBody().readAllBytes();
                Map<String, Object> body = in.length == 0 ? Map.of() : Json.readMap(new String(in, StandardCharsets.UTF_8));
                String path = ex.getRequestURI().getPath();
                requests.add(new Req(path, body, ex.getRequestHeaders().getFirst(WebhookChannel.SIG_HEADER)));
                byte[] out = Json.write(reply.apply(path, body)).getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, out.length);
                ex.getResponseBody().write(out);
                ex.close();
            });
            server.start();
        }

        String url(String path) {
            return "http://127.0.0.1:" + server.getAddress().getPort() + path;
        }

        List<Map<String, Object>> bodies(String pathSuffix) {
            return requests.stream().filter(r -> r.path().endsWith(pathSuffix)).map(Req::body).toList();
        }

        List<String> texts(String pathSuffix) {
            return bodies(pathSuffix).stream().map(b -> String.valueOf(b.get("text"))).toList();
        }
    }

    /** Like {@link TestConn#until} but shows what the fake server received when the condition fails. */
    void waitFor(java.util.function.BooleanSupplier cond, long ms) throws InterruptedException {
        try {
            TestConn.until(cond, ms);
        } catch (AssertionError e) {
            throw new AssertionError(e.getMessage() + "; requests: " + (http == null ? "-" : http.requests), e);
        }
    }

    @AfterEach
    void tearDown() {
        if (router != null) {
            router.stop();
        }
        if (http != null) {
            http.server.stop(0);
        }
    }

    GatewayService gateway(FakeProvider fake) {
        AgentLoop loop = Loops.loop(ws, fake);
        return new GatewayService(loop, ws, 4, 0.2);
    }

    ChannelRouter router(GatewayService gw, Map<String, ChannelAdapter> adapters, double editIntervalS) {
        router = new ChannelRouter(gw, adapters, editIntervalS, null);
        router.start();
        return router;
    }

    WebhookChannel webhook(Map<String, String> targets) throws Exception {
        http = new FakeHttp();
        return new WebhookChannel(SECRET, http.url("/reply"), targets);
    }

    static WebhookChannel.HttpResult say(WebhookChannel wh, String peer, String text) {
        byte[] b = Json.write(Map.of("peer_id", peer, "text", text)).getBytes(StandardCharsets.UTF_8);
        return wh.handleHttp(b, WebhookChannel.sign(SECRET, b));
    }

    // ---------------------------------------------------------------- approval wording
    @ParameterizedTest
    @ValueSource(strings = {"允许", "允许执行", "「允许」执行", " 允许。", "好的，允许", "同意", "OK", "y", "可以执行"})
    void isApprovalAccepts(String text) {
        assertThat(ChannelRouter.isApproval(text)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"不允许", "别执行", "拒绝", "no", "允许吗？不", "删吧", "", "  ", "先等等", "cancel"})
    void isApprovalRejects(String text) {
        assertThat(ChannelRouter.isApproval(text)).isFalse();
    }

    @Test
    void signVerify() {
        byte[] body = "{\"text\":\"hi\"}".getBytes(StandardCharsets.UTF_8);
        assertThat(WebhookChannel.verify(SECRET, body, WebhookChannel.sign(SECRET, body))).isTrue();
        assertThat(WebhookChannel.verify(SECRET, body, WebhookChannel.sign("other", body))).isFalse();
        assertThat(WebhookChannel.verify(SECRET, body, null)).isFalse();
        assertThat(WebhookChannel.verify("", body, WebhookChannel.sign(SECRET, body))).isFalse(); // empty secret never authenticates
    }

    // ---------------------------------------------------------------- webhook
    @Test
    void webhookInboundReplyAndSignature() throws Exception {
        GatewayService gw = gateway(FakeProvider.of(List.of("你好，我是 Coloop")));
        WebhookChannel wh = webhook(Map.of());
        router(gw, Map.of("webhook", wh), 1.0);
        byte[] body = Json.write(Map.of("peer_id", "alice", "text", "你好")).getBytes(StandardCharsets.UTF_8);
        assertThat(wh.handleHttp(body, "sha256=bad").status()).isEqualTo(401);
        byte[] nope = "nope".getBytes(StandardCharsets.UTF_8);
        assertThat(wh.handleHttp(nope, WebhookChannel.sign(SECRET, nope)).status()).isEqualTo(400);
        WebhookChannel.HttpResult r = wh.handleHttp(body, WebhookChannel.sign(SECRET, body));
        assertThat(r.status()).isEqualTo(202);
        assertThat(r.body()).containsEntry("peer_id", "alice");
        waitFor(() -> !http.requests.isEmpty(), 5000);
        FakeHttp.Req post = http.requests.getFirst();
        assertThat(post.body()).containsEntry("peer_id", "alice").containsEntry("text", "你好，我是 Coloop")
                .containsEntry("kind", "final");
        assertThat(post.sig()).startsWith("sha256=");
        assertThat(gw.getSessions()).containsKey("ch-webhook-alice");
    }

    @Test
    void webhookApprovalByTextReply() throws Exception {
        Files.writeString(ws.resolve("v.txt"), "x");
        GatewayService gw = gateway(FakeProvider.of(
                List.of(new LlmEvent.ToolCall("c1", "exec", Map.of("command", "rm v.txt"))), List.of("已删除")));
        WebhookChannel wh = webhook(Map.of());
        router(gw, Map.of("webhook", wh), 1.0);
        assertThat(say(wh, "bob", "删掉 v.txt").status()).isEqualTo(202);
        waitFor(() -> !http.requests.isEmpty(), 5000);
        assertThat(http.texts("/reply").getFirst()).contains("需要确认").contains("rm v.txt");
        assertThat(say(wh, "bob", "「允许」执行").status()).isEqualTo(202); // a live user replied with the prompt's wording
        waitFor(() -> http.requests.size() >= 3, 5000);
        assertThat(ws.resolve("v.txt")).doesNotExist();
        assertThat(http.texts("/reply").subList(1, 3)).containsExactly("已允许，继续执行。", "已删除");
    }

    @Test
    void timedOutApprovalDoesNotSwallowNextMessage() throws Exception {
        Files.writeString(ws.resolve("v.txt"), "x");
        GatewayService gw = gateway(FakeProvider.of(
                List.of(new LlmEvent.ToolCall("c1", "exec", Map.of("command", "rm v.txt"))), List.of("没删"), List.of("你好呀")));
        gw.getLoop().getApprovals().setTimeoutS(0.2);
        WebhookChannel wh = webhook(Map.of());
        router(gw, Map.of("webhook", wh), 1.0);
        say(wh, "carol", "删掉 v.txt");
        waitFor(() -> http.texts("/reply").contains("没删"), 5000);
        assertThat(ws.resolve("v.txt")).exists();
        say(wh, "carol", "打个招呼"); // must start a new turn, not be read as the expired approval's answer
        waitFor(() -> http.texts("/reply").contains("你好呀"), 5000);
        assertThat(http.texts("/reply")).noneMatch(t -> t.contains("已拒绝"));
    }

    @Test
    void webhookDoesNotShowReasoning() throws Exception {
        GatewayService gw = gateway(FakeProvider.of(List.of(new LlmEvent.ReasoningDelta("内部思考"), "你好")));
        WebhookChannel wh = webhook(Map.of());
        router(gw, Map.of("webhook", wh), 1.0);
        say(wh, "dave", "hi");
        waitFor(() -> !http.requests.isEmpty(), 5000);
        assertThat(http.texts("/reply")).containsExactly("你好");
        assertThat(wh.supportsReasoning()).isFalse();
    }

    @Test
    void cronDeliveryThroughRouter() throws Exception {
        GatewayService gw = gateway(FakeProvider.of());
        http = new FakeHttp();
        WebhookChannel wh = new WebhookChannel(SECRET, http.url("/default"), Map.of("ops", http.url("/ops")));
        router(gw, Map.of("webhook", wh), 1.0);
        assertThat(router.deliver("webhook", "ops", "每日报告")).isEqualTo("webhook:ops ok");
        assertThat(http.bodies("/ops").getFirst()).containsEntry("peer_id", "ops").containsEntry("text", "每日报告");
        assertThatThrownBy(() -> router.deliver("telegram", "1", "x")).hasMessageContaining("not enabled");
    }

    // ---------------------------------------------------------------- telegram
    /** Minimal Bot API on the fake server: queued getUpdates, message ids for sendMessage. */
    static void telegramApi(FakeHttp http, List<Map<String, Object>> updates) {
        AtomicInteger nextId = new AtomicInteger(100);
        http.reply = (path, body) -> {
            String method = path.substring(path.lastIndexOf('/') + 1);
            return switch (method) {
                case "getUpdates" -> {
                    List<Map<String, Object>> ups;
                    synchronized (updates) {
                        ups = List.copyOf(updates);
                        updates.clear();
                    }
                    yield Map.of("ok", true, "result", ups);
                }
                case "sendMessage" -> Map.of("ok", true, "result", Map.of("message_id", nextId.incrementAndGet()));
                default -> Map.of("ok", true, "result", true);
            };
        };
    }

    static Map<String, Object> msg(long chat, String text, int uid) {
        return Map.of("update_id", uid, "message", Map.of("chat", Map.of("id", chat, "type", "private"),
                "from", Map.of("id", chat), "text", text));
    }

    static void update(TelegramChannel tg, Map<String, Object> u) throws Exception {
        tg.handleUpdate(Json.tree(Json.write(u)));
    }

    @Test
    void telegramPairingStreamingEditsAndButtons() throws Exception {
        Files.writeString(ws.resolve("v.txt"), "x");
        http = new FakeHttp();
        telegramApi(http, new java.util.ArrayList<>());
        GatewayService gw = gateway(new FakeProvider(List.of(
                List.of("一", "二", "三", "四", "五", "六", "七", "八", "九", "十"),
                List.of(new LlmEvent.ToolCall("c1", "exec", Map.of("command", "rm v.txt"))),
                List.of("删好了")), 30));
        TelegramChannel tg = new TelegramChannel("TOKEN", List.of("42"), http.url(""),
                java.net.http.HttpClient.newHttpClient(), 0, false);
        router(gw, Map.of("telegram", tg), 0.1);
        // stranger → pairing code, no session
        update(tg, msg(7, "hi", 1));
        String code = tg.pendingPairs().keySet().iterator().next();
        assertThat(http.texts("/sendMessage").getLast()).contains(code);
        assertThat(gw.getSessions()).doesNotContainKey("ch-telegram-7");
        assertThat(tg.approvePairing(code)).isEqualTo("7");
        assertThat(tg.allowed()).contains("7");
        // allowed chat → streamed reply: one message, then edits, final text complete
        update(tg, msg(42, "数数", 1));
        waitFor(() -> http.texts("/editMessageText").contains("一二三四五六七八九十"), 5000);
        assertThat(http.bodies("/sendMessage").stream().filter(b -> "42".equals(String.valueOf(b.get("chat_id"))))).hasSize(1);
        // approval → inline buttons → callback answers it
        update(tg, msg(42, "删 v.txt", 2));
        waitFor(() -> http.bodies("/sendMessage").stream().anyMatch(b -> b.containsKey("reply_markup")), 5000);
        Map<String, Object> withButtons = http.bodies("/sendMessage").stream().filter(b -> b.containsKey("reply_markup"))
                .findFirst().orElseThrow();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> buttons = ((List<List<Map<String, Object>>>) ((Map<String, Object>) withButtons
                .get("reply_markup")).get("inline_keyboard")).getFirst();
        assertThat(buttons.stream().map(b -> b.get("text"))).containsExactly("允许本次", "本会话允许", "拒绝");
        update(tg, Map.of("update_id", 3, "callback_query", Map.of("id", "cb1", "data", buttons.getFirst().get("callback_data"),
                "message", Map.of("chat", Map.of("id", 42)))));
        waitFor(() -> !Files.exists(ws.resolve("v.txt")), 5000);
        assertThat(http.bodies("/answerCallbackQuery").getLast()).containsEntry("text", "已允许");
    }

    @Test
    void telegramLongMessageSplit() throws Exception {
        http = new FakeHttp();
        telegramApi(http, new java.util.ArrayList<>());
        TelegramChannel tg = new TelegramChannel("T", List.of(), http.url(""), java.net.http.HttpClient.newHttpClient(), 0, false);
        tg.send("1", Outbound.text("x".repeat(9000)));
        assertThat(http.texts("/sendMessage").stream().map(String::length)).containsExactly(4096, 4096, 808);
    }

    @Test
    void telegramPollerDoesNotSpinOnEmptyUpdates() throws Exception {
        http = new FakeHttp();
        List<Map<String, Object>> updates = new java.util.ArrayList<>(List.of(msg(42, "hi", 1)));
        telegramApi(http, updates);
        List<String> got = new CopyOnWriteArrayList<>();
        TelegramChannel tg = new TelegramChannel("T", List.of("42"), http.url(""), java.net.http.HttpClient.newHttpClient(), 0, true);
        tg.start(m -> got.add(m.text()));
        Thread.sleep(500);
        tg.stop();
        assertThat(got).containsExactly("hi");
        assertThat(http.bodies("/getUpdates").size()).isLessThanOrEqualTo(3);
        assertThat(String.valueOf(http.bodies("/getUpdates").getLast().get("offset"))).isEqualTo("2");
    }
}
