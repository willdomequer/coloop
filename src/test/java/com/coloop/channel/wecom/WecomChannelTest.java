package com.coloop.channel.wecom;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.coloop.agent.Loops;
import com.coloop.app.GatewayRuntime;
import com.coloop.channel.core.ChannelRouter;
import com.coloop.channel.core.Inbound;
import com.coloop.channel.core.Outbound;
import com.coloop.common.Texts;
import com.coloop.config.ColoopConfig;
import com.coloop.gateway.TestConn;
import com.coloop.gateway.service.GatewayService;
import com.coloop.llm.model.ChatRequest;
import com.coloop.llm.model.LlmEvent;
import com.coloop.llm.provider.FakeProvider;
import com.coloop.llm.provider.Provider;

class WecomChannelTest {
    @TempDir
    Path ws;
    FakeWecom fake;
    WecomChannel ch;
    ChannelRouter router;

    @AfterEach
    void tearDown() throws Exception {
        if (router != null) {
            router.stop();
        } else if (ch != null) {
            ch.stop();
        }
        if (fake != null) {
            fake.close();
        }
    }

    static WecomChannel channel(List<String> allow, String url, double editS, String welcome, String thinking,
                                boolean show, int tail, double heartbeatS) {
        return new WecomChannel("BOT", "SEC", allow, url, editS, welcome, thinking, show, tail, heartbeatS, 5);
    }

    WecomChannel channel(List<String> allow, double editS) {
        return channel(allow, fake.url(), editS, "", "思考中…", true, 600, 30);
    }

    static Map<String, Object> textMsg(String user, String text, String msgid, String chatid) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("msgid", msgid != null ? msgid : Texts.shortId(12));
        body.put("aibotid", "BOT");
        body.put("chattype", chatid != null ? "group" : "single");
        body.put("from", Map.of("userid", user));
        body.put("msgtype", "text");
        body.put("text", Map.of("content", text));
        if (chatid != null) {
            body.put("chatid", chatid);
        }
        return body;
    }

    static Map<String, Object> textMsg(String user, String text) {
        return textMsg(user, text, null, null);
    }

    void routed(Provider provider, WecomChannel channel, double editS) throws Exception {
        GatewayService gw = new GatewayService(Loops.loop(ws, provider), ws, 4, 0.2);
        ch = channel;
        router = new ChannelRouter(gw, Map.of("wecom", ch), editS, null);
        router.start();
        TestConn.until(() -> fake.subscriptions.get() >= 1, 5000);
    }

    /** All streams that were opened were also finished — and the last frame has finish=true. */
    void allStreamsFinished() {
        Set<Object> opened = new HashSet<>();
        Set<Object> finished = new HashSet<>();
        for (Map<String, Object> s : fake.streams()) {
            opened.add(s.get("id"));
            if (Boolean.TRUE.equals(s.get("finish"))) {
                finished.add(s.get("id"));
            }
        }
        assertThat(finished).isEqualTo(opened);
    }

    @Test
    void splitBytesAndExtractText() {
        String text = "中".repeat(9000); // 27000 bytes
        List<String> parts = WecomChannel.splitBytes(text, WecomChannel.MAX_BYTES);
        assertThat(String.join("", parts)).isEqualTo(text);
        assertThat(parts).hasSize(2).allMatch(p -> p.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= WecomChannel.MAX_BYTES);
        assertThat(WecomChannel.splitBytes("", WecomChannel.MAX_BYTES)).containsExactly("");
        assertThat(WecomChannel.extractText(Map.of("msgtype", "voice", "voice", Map.of("content", "语音转文字")), false))
                .isEqualTo("语音转文字");
        Map<String, Object> mixed = Map.of("msgtype", "mixed", "mixed", Map.of("msg_item", List.of(
                Map.of("msgtype", "text", "text", Map.of("content", "看这个")),
                Map.of("msgtype", "image", "image", Map.of("url", "u")))));
        assertThat(WecomChannel.extractText(mixed, false)).isEqualTo("看这个\n[图片]");
        assertThat(WecomChannel.extractText(Map.of("msgtype", "image", "image", Map.of("url", "u")), false)).isNull();
        Map<String, Object> quoted = Map.of("msgtype", "text", "text", Map.of("content", "@Coloop 总结一下"),
                "quote", Map.of("msgtype", "text", "text", Map.of("content", "第一行\n第二行")));
        assertThat(WecomChannel.extractText(quoted, true)).isEqualTo("> 第一行\n> 第二行\n\n总结一下");
    }

    @Test
    void streamedReplyThroughGateway() throws Exception {
        fake = new FakeWecom(true);
        routed(new FakeProvider(List.of(List.of("一", "二", "三", "四", "五", "六", "七", "八", "九", "十")), 30),
                channel(List.of("alice"), 0.05), 0.01);
        String rid = fake.push(textMsg("alice", "数数"));
        TestConn.until(() -> fake.streams().stream().anyMatch(s -> Boolean.TRUE.equals(s.get("finish"))), 5000);
        List<Map<String, Object>> replies = fake.sent();
        assertThat(replies).allMatch(r -> rid.equals(FakeWecom.reqId(r)));
        List<Map<String, Object>> streams = fake.streams();
        assertThat(streams.stream().map(s -> s.get("id")).distinct()).hasSize(1); // the "thinking" bubble became the answer
        assertThat(streams.getFirst()).containsEntry("content", "思考中…").containsEntry("finish", false);
        assertThat(streams.stream().filter(s -> Boolean.TRUE.equals(s.get("finish")))).hasSize(1);
        assertThat(streams.getLast()).containsEntry("content", "一二三四五六七八九十").containsEntry("finish", true);
        assertThat(streams.size()).isGreaterThanOrEqualTo(3); // at least one intermediate refresh
    }

    @Test
    void approvalByTextReply() throws Exception {
        Files.writeString(ws.resolve("v.txt"), "x");
        fake = new FakeWecom(true);
        routed(FakeProvider.of(List.of(new LlmEvent.ToolCall("c1", "exec", Map.of("command", "rm v.txt"))), List.of("已删除")),
                channel(List.of("*"), 0.05), 1.0);
        fake.push(textMsg("bob", "删掉 v.txt"));
        TestConn.until(() -> fake.contents().stream().anyMatch(c -> c.contains("需要确认")), 5000);
        Map<String, Object> prompt = fake.streams().stream().filter(s -> String.valueOf(s.get("content")).contains("需要确认"))
                .findFirst().orElseThrow();
        assertThat(prompt.get("finish")).isEqualTo(true);
        assertThat(String.valueOf(prompt.get("content"))).contains("rm v.txt").contains("允许");
        String rid2 = fake.push(textMsg("bob", "允许执行"));
        TestConn.until(() -> fake.contents().contains("已删除"), 5000);
        assertThat(ws.resolve("v.txt")).doesNotExist();
        Map<String, Object> last = fake.sent().getLast();
        assertThat(FakeWecom.stream(last)).containsEntry("finish", true).containsEntry("content", "已删除");
        assertThat(FakeWecom.reqId(last)).isEqualTo(rid2);
        assertThat(fake.contents()).contains("已允许，继续执行。");
        Thread.sleep(100);
        allStreamsFinished();
    }

    @Test
    void pairingGroupMentionDedupeUnsupportedAndWelcome() throws Exception {
        fake = new FakeWecom(true);
        List<Inbound> got = new CopyOnWriteArrayList<>();
        ch = channel(List.of(), fake.url(), 2.5, "欢迎使用", "思考中…", true, 600, 30);
        ch.start(got::add);
        TestConn.until(() -> fake.subscriptions.get() >= 1, 5000);
        // stranger → pairing code, nothing reaches the agent
        fake.push(textMsg("bob", "hi"));
        TestConn.until(() -> !fake.sent().isEmpty(), 5000);
        String code = ch.pendingPairs().keySet().iterator().next();
        assertThat(fake.contents().getLast()).contains(code);
        assertThat(fake.streams().getLast().get("finish")).isEqualTo(true);
        assertThat(got).isEmpty();
        assertThat(ch.approvePairing(code)).isEqualTo("bob");
        assertThat(ch.allowed()).contains("bob");
        // group @mention: peer is the chat id, the mention is stripped; a re-delivered msgid is dropped
        Map<String, Object> body = textMsg("bob", "@Coloop 你好", "m1", "g1");
        fake.push(body);
        fake.push(body);
        TestConn.until(() -> !got.isEmpty(), 5000);
        Thread.sleep(100);
        assertThat(got).hasSize(1);
        Inbound in = got.getFirst();
        assertThat(List.of(in.peerId(), in.senderId(), in.text(), in.peerType())).containsExactly("g1", "bob", "你好", "group");
        // unsupported type → polite reply
        fake.push(Map.of("msgid", "m2", "chattype", "single", "from", Map.of("userid", "bob"), "msgtype", "file",
                "file", Map.of("url", "u")));
        TestConn.until(() -> fake.contents().getLast().contains("只支持文字"), 5000);
        // enter_chat → welcome via aibot_respond_welcome_msg with the event's req_id
        String rid = fake.push(Map.of("msgid", "e1", "chattype", "single", "from", Map.of("userid", "bob"),
                "msgtype", "event", "event", Map.of("eventtype", "enter_chat")), "aibot_event_callback");
        TestConn.until(() -> !fake.sent("aibot_respond_welcome_msg").isEmpty(), 5000);
        Map<String, Object> w = fake.sent("aibot_respond_welcome_msg").getFirst();
        assertThat(FakeWecom.reqId(w)).isEqualTo(rid);
        assertThat(w.get("body").toString()).contains("欢迎使用");
    }

    @Test
    void proactivePushSplitAndExpiredStream() throws Exception {
        fake = new FakeWecom(true);
        ch = channel(List.of("*"), fake.url(), 2.5, "", "", true, 600, 30);
        ch.start(m -> { });
        TestConn.until(() -> fake.subscriptions.get() >= 1, 5000);
        // cron delivery: aibot_send_msg markdown, split by bytes
        ch.send("u1", Outbound.fin("中".repeat(9000)));
        List<Map<String, Object>> pushes = fake.sent("aibot_send_msg");
        assertThat(pushes.stream().map(p -> String.valueOf(((Map<?, ?>) p.get("body")).get("chatid"))).toList()).containsExactly("u1", "u1");
        assertThat(pushes.stream().map(p -> String.valueOf(((Map<?, ?>) ((Map<?, ?>) p.get("body")).get("markdown")).get("content")))
                .reduce("", String::concat)).isEqualTo("中".repeat(9000));
        // no conversation in the last 24 h → proactive push only when done
        assertThat(ch.send("u2", Outbound.text("partial"))).isNull();
        assertThat(fake.sent("aibot_send_msg")).hasSize(2);
        // a stream older than the platform's 10 minutes: the final text goes out as a fresh message
        fake.push(textMsg("u3", "hi"));
        TestConn.until(() -> ch.liveReq("u3") != null, 5000);
        String sid = ch.send("u3", Outbound.text("第一版"));
        TestConn.until(() -> !fake.sent().isEmpty(), 5000);
        double ttl = WecomChannel.streamTtlS;
        try {
            WecomChannel.streamTtlS = 0.0;
            ch.send("u3", Outbound.builder().text("最终版").kind("edit").messageId(sid).done(true).build());
        } finally {
            WecomChannel.streamTtlS = ttl;
        }
        Map<String, Object> last = fake.streams().getLast();
        assertThat(last.get("id")).isNotEqualTo(sid);
        assertThat(last).containsEntry("finish", true).containsEntry("content", "最终版");
    }

    @Test
    void heartbeatReconnectAndKicked() throws Exception {
        fake = new FakeWecom(true);
        ch = channel(List.of(), fake.url(), 2.5, "", "思考中…", true, 600, 0.05);
        ch.start(m -> { });
        TestConn.until(() -> fake.subscriptions.get() >= 1, 5000);
        TestConn.until(() -> fake.sent("ping").size() >= 2, 5000);
        // server drops the connection → client reconnects and subscribes again
        fake.dropConnection();
        TestConn.until(() -> fake.subscriptions.get() >= 2, 5000);
        TestConn.until(ch::isConnected, 5000);
        assertThat(fake.connections.get()).isEqualTo(2);
        assertThat(ch.status()).isEqualTo("connected");
        // another instance took over → disconnected_event, then close: no reconnect
        fake.push(Map.of("msgid", "d1", "msgtype", "event", "event", Map.of("eventtype", "disconnected_event"),
                "from", Map.of("userid", "")), "aibot_event_callback");
        TestConn.until(ch::isKicked, 5000);
        fake.dropConnection();
        ch.join(5000);
        Thread.sleep(200);
        assertThat(fake.connections.get()).isEqualTo(2);
        assertThat(ch.status()).startsWith("stopped");
    }

    @Test
    void badCredentialsStopRetrying() throws Exception {
        fake = new FakeWecom(false);
        ch = new WecomChannel("BOT", "WRONG", List.of(), fake.url(), 2.5, "", "思考中…", true, 600, 30, 5);
        ch.start(m -> { });
        ch.join(5000);
        assertThat(ch.getAuthError()).contains("40058");
        assertThat(fake.connections.get()).isEqualTo(1);
        assertThat(ch.isConnected()).isFalse();
        assertThat(ch.status()).startsWith("auth failed");
    }

    @Test
    void configuredOnlyWithCredentials() {
        ColoopConfig cfg = new ColoopConfig();
        cfg.getChannels().getWecom().setEnabled(true);
        cfg.getChannels().getWecom().setBotIdEnv("COLOOP_TEST_NO_SUCH_BOT");
        cfg.getChannels().getWecom().setSecretEnv("COLOOP_TEST_NO_SUCH_SECRET");
        List<String> warnings = new CopyOnWriteArrayList<>();
        assertThat(GatewayRuntime.configuredChannels(cfg, warnings::add)).doesNotContainKey("wecom");
        assertThat(warnings).anyMatch(w -> w.contains("COLOOP_TEST_NO_SUCH_BOT"));
    }

    /** Streams reasoning, then the answer, with small gaps so the reasoning spans measurable time. */
    static final class Thinking implements Provider {
        @Override
        public void stream(ChatRequest request, Consumer<LlmEvent> sink) {
            for (String chunk : List.of("先看", "一下", "文件")) {
                sink.accept(new LlmEvent.ReasoningDelta(chunk));
                try {
                    Thread.sleep(80);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            sink.accept(new LlmEvent.TextDelta("好"));
            sink.accept(new LlmEvent.StreamEnd("stop"));
        }
    }

    @Test
    void streamsThinkingBlockAndFoldsWithDuration() throws Exception {
        fake = new FakeWecom(true);
        routed(new Thinking(), channel(List.of("alice"), fake.url(), 0.05, "", "思考中…", true, 100, 30), 0.02);
        fake.push(textMsg("alice", "看看"));
        TestConn.until(() -> fake.streams().stream().anyMatch(s -> Boolean.TRUE.equals(s.get("finish"))), 5000);
        List<String> contents = fake.contents();
        String fin = contents.getLast();
        List<String> mid = contents.subList(0, contents.size() - 1).stream().filter(c -> c.startsWith("<think>")).toList();
        assertThat(mid).anyMatch(c -> c.contains("先看") && c.endsWith("思考中…</think>")); // reasoning scrolls in, status below
        assertThat(fin).startsWith("<think>先看一下文件").contains("</think>").endsWith("\n\n好");
        double secs = Double.parseDouble(fin.split("用时 ")[1].split(" 秒")[0]);
        assertThat(secs).isBetween(0.15, 2.0);
        assertThat(contents.stream().filter(fin::equals)).hasSize(1);
        allStreamsFinished();
    }

    @Test
    void renderLimitsThinkingTailAndHandlesNoThinking() {
        WecomChannel c = channel(List.of(), "ws://x", 2.5, "", "思考中…", true, 5, 30);
        String out = c.render("答案", "0123456789", "思考中…", 2300, true);
        assertThat(out).startsWith("<think>56789").doesNotContain("0123").contains("用时 2.3 秒").endsWith("\n\n答案");
        assertThat(c.render("答案", "0123456789", "思考中…", 0, false)).isEqualTo("<think>56789\n\n思考中…</think>\n\n答案");
        assertThat(c.render("答案", "想法", "思考中…", 100, false)).isEqualTo("<think>想法\n\n思考中…</think>\n\n答案");
        WecomChannel off = channel(List.of(), "ws://x", 2.5, "", "思考中…", false, 600, 30);
        assertThat(off.render("答案", "想法", "思考中…", 100, false)).isEqualTo("答案");
        assertThat(off.render("", "", "思考中…", 0, false)).isEqualTo("思考中…");
    }

    @Test
    void routerKeepsOnlyLastRoundThinking() throws Exception {
        fake = new FakeWecom(true);
        routed(FakeProvider.of(
                List.of(new LlmEvent.ReasoningDelta("第一轮想法"), "x", new LlmEvent.ToolCall("c1", "exec", Map.of("command", "echo hi"))),
                List.of(new LlmEvent.ReasoningDelta("第二轮想法"), "最终回答")), channel(List.of("alice"), 0.05), 0.01);
        fake.push(textMsg("alice", "跑一下"));
        TestConn.until(() -> fake.streams().stream().anyMatch(s -> Boolean.TRUE.equals(s.get("finish"))), 5000);
        String fin = fake.contents().getLast();
        assertThat(fin).contains("第二轮想法").doesNotContain("第一轮想法").endsWith("最终回答");
    }
}
