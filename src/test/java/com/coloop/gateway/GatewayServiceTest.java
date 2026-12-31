package com.coloop.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.coloop.agent.Loops;
import com.coloop.agent.service.AgentLoop;
import com.coloop.gateway.protocol.ProtocolException;
import com.coloop.gateway.service.GatewayService;
import com.coloop.llm.model.LlmEvent;
import com.coloop.llm.provider.FakeProvider;

class GatewayServiceTest {
    @TempDir
    Path ws;

    GatewayService gw(FakeProvider fake) {
        AgentLoop loop = Loops.loop(ws, fake);
        return new GatewayService(loop, ws, 4, 0.2);
    }

    static Map<String, Object> send(GatewayService gw, GatewayService.ClientInfo c, String key, String text, String mode) {
        return gw.chatSend(c, Map.of("sessionKey", key, "text", text, "mode", mode));
    }

    @Test
    void followupRunsInOrderAndTwoSubscribersSeeSameEvents() throws Exception {
        GatewayService gw = gw(new FakeProvider(List.of(List.of("一"), List.of("二")), 20));
        TestConn a = new TestConn("a");
        TestConn b = new TestConn("b");
        var ca = gw.attach(a, "a", "");
        var cb = gw.attach(b, "b", "");
        cb.getSubscriptions().add("k");
        var r1 = send(gw, ca, "k", "first", "followup");
        var r2 = send(gw, ca, "k", "second", "followup");
        assertThat(gw.waitRun((String) r1.get("runId"), 5.0).get("text")).isEqualTo("一");
        assertThat(gw.waitRun((String) r2.get("runId"), 5.0).get("text")).isEqualTo("二");
        List<Object> endsA = a.agent(p -> "end".equals(p.get("phase"))).stream().map(p -> p.get("text")).toList();
        List<Object> endsB = b.agent(p -> "end".equals(p.get("phase"))).stream().map(p -> p.get("text")).toList();
        assertThat(endsA).containsExactly("一", "二");
        assertThat(endsB).isEqualTo(endsA);
    }

    @Test
    void unsubscribedClientGetsNoAgentEvents() throws Exception {
        GatewayService gw = gw(FakeProvider.of(List.of("hi")));
        TestConn a = new TestConn("a");
        TestConn other = new TestConn("o");
        var ca = gw.attach(a, "a", "");
        gw.attach(other, "o", "");
        gw.waitRun((String) send(gw, ca, "k", "x", "followup").get("runId"), 5.0);
        assertThat(other.events("agent")).isEmpty();
        assertThat(a.events("agent")).isNotEmpty();
    }

    @Test
    void idempotencyKeyDedupes() {
        GatewayService gw = gw(FakeProvider.of(List.of("hi")));
        var c = gw.attach(new TestConn("a"), "a", "");
        var r1 = gw.chatSend(c, Map.of("sessionKey", "k", "text", "x", "idempotencyKey", "i1"));
        var r2 = gw.chatSend(c, Map.of("sessionKey", "k", "text", "x", "idempotencyKey", "i1"));
        assertThat(r2.get("runId")).isEqualTo(r1.get("runId"));
        assertThat(r2.get("duplicate")).isEqualTo(true);
    }

    @Test
    void interruptAbortsCurrentAndRunsNext() throws Exception {
        GatewayService gw = gw(new FakeProvider(List.of(List.of("a", "b", "c", "d", "e", "f"), List.of("新")), 100));
        TestConn t = new TestConn("t");
        var c = gw.attach(t, "t", "");
        var r1 = send(gw, c, "k", "long", "followup");
        TestConn.until(() -> !t.agent(p -> "assistant".equals(p.get("stream"))).isEmpty(), 3000);
        var r2 = send(gw, c, "k", "urgent", "interrupt");
        assertThat(gw.waitRun((String) r1.get("runId"), 5.0).get("status")).isEqualTo("aborted");
        assertThat(gw.waitRun((String) r2.get("runId"), 5.0).get("text")).isEqualTo("新");
    }

    @Test
    void steerInjectsIntoRunningRun() throws Exception {
        FakeProvider fake = new FakeProvider(List.of(List.of(new LlmEvent.ToolCall("c1", "exec",
                Map.of("command", "sleep 0.5"))), List.of("ok")), 0);
        GatewayService gw = gw(fake);
        TestConn t = new TestConn("t");
        var c = gw.attach(t, "t", "");
        var r1 = send(gw, c, "k", "go", "followup");
        TestConn.until(() -> !t.agent(p -> "tool".equals(p.get("stream"))).isEmpty(), 3000);
        var r2 = send(gw, c, "k", "also check README", "steer");
        assertThat(r2.get("steered")).isEqualTo(true);
        gw.waitRun((String) r1.get("runId"), 5.0);
        assertThat(t.agent(p -> "steer".equals(p.get("stream")))).hasSize(1);
        assertThat(fake.getCalls().get(1).getMessages().getLast().get("content")).isEqualTo("also check README");
    }

    @Test
    void steerAfterLastSafePointBecomesNextRun() throws Exception {
        // the only turn is already streaming its final answer: there is no later safe point in this run
        FakeProvider fake = new FakeProvider(List.of(List.of("a", "b", "c", "d"), List.of("second")), 100);
        GatewayService gw = gw(fake);
        TestConn t = new TestConn("t");
        var c = gw.attach(t, "t", "");
        var r1 = send(gw, c, "k", "first", "followup");
        TestConn.until(() -> !t.agent(p -> "assistant".equals(p.get("stream"))).isEmpty(), 3000);
        assertThat(send(gw, c, "k", "late words", "steer").get("steered")).isEqualTo(true);
        assertThat(gw.waitRun((String) r1.get("runId"), 5.0).get("text")).isEqualTo("abcd");
        TestConn.until(() -> t.agent(p -> "end".equals(p.get("phase"))).size() == 2, 5000);
        assertThat(t.agent(p -> "end".equals(p.get("phase"))).getLast().get("text")).isEqualTo("second");
        assertThat(fake.getCalls().get(1).getMessages().getLast().get("content")).isEqualTo("late words");
    }

    @Test
    void collectMergesOnFlushAndTimeout() throws Exception {
        FakeProvider fake = FakeProvider.of(List.of("merged"), List.of("timed"));
        GatewayService gw = gw(fake);
        var c = gw.attach(new TestConn("t"), "t", "");
        send(gw, c, "k", "a", "collect");
        send(gw, c, "k", "b", "collect");
        var f = gw.flushCollect("k");
        assertThat(f.get("merged")).isEqualTo(2);
        gw.waitRun((String) f.get("runId"), 5.0);
        assertThat(fake.getCalls().getFirst().getMessages().getLast().get("content")).isEqualTo("a\n\nb");
        send(gw, c, "k", "c", "collect");
        TestConn.until(() -> fake.getCalls().size() == 2, 3000); // collect window 0.2s
    }

    @Test
    void approvalRoutedAsEventAndAnswered() throws Exception {
        Files.writeString(ws.resolve("v.txt"), "x");
        GatewayService gw = gw(FakeProvider.of(List.of(new LlmEvent.ToolCall("c1", "exec", Map.of("command", "rm v.txt"))),
                List.of("deleted")));
        TestConn t = new TestConn("t");
        var c = gw.attach(t, "t", "");
        t.onFrame = f -> {
            if ("approval".equals(f.get("event")) && "request".equals(((Map<?, ?>) f.get("payload")).get("phase"))) {
                Thread.ofVirtual().start(() -> gw.respond("approval", (String) ((Map<?, ?>) f.get("payload")).get("approvalId"),
                        "allow_once"));
            }
        };
        var r = send(gw, c, "k", "delete", "followup");
        assertThat(gw.waitRun((String) r.get("runId"), 5.0).get("text")).isEqualTo("deleted");
        assertThat(ws.resolve("v.txt")).doesNotExist();
        assertThat(t.events("approval")).extracting(p -> p.get("phase")).containsExactly("request", "resolved");
        assertThatThrownBy(() -> gw.respond("approval", "nope", "allow_once")).isInstanceOf(ProtocolException.class);
    }

    @Test
    void abortWhileWaitingForApprovalDenies() throws Exception {
        Files.writeString(ws.resolve("v.txt"), "x");
        GatewayService gw = gw(FakeProvider.of(List.of(new LlmEvent.ToolCall("c1", "exec", Map.of("command", "rm v.txt"))),
                List.of("never")));
        TestConn t = new TestConn("t");
        var c = gw.attach(t, "t", "");
        var r = send(gw, c, "k", "delete", "followup");
        TestConn.until(() -> !t.events("approval").isEmpty(), 3000);
        gw.chatAbort(Map.of("sessionKey", "k"));
        assertThat(gw.waitRun((String) r.get("runId"), 5.0).get("status")).isEqualTo("aborted");
        assertThat(ws.resolve("v.txt")).exists();
        assertThat(gw.getPending()).isEmpty();
    }

    @Test
    void clarifyRoutedToClients() throws Exception {
        GatewayService gw = gw(FakeProvider.of(List.of(new LlmEvent.ToolCall("c1", "clarify",
                Map.of("question", "哪个?", "options", List.of("A", "B")))), List.of("ok")));
        TestConn t = new TestConn("t");
        var c = gw.attach(t, "t", "");
        t.onFrame = f -> {
            if ("clarify".equals(f.get("event")) && "request".equals(((Map<?, ?>) f.get("payload")).get("phase"))) {
                Thread.ofVirtual().start(() -> gw.respond("clarify", (String) ((Map<?, ?>) f.get("payload")).get("clarifyId"), "B"));
            }
        };
        gw.waitRun((String) send(gw, c, "k", "x", "followup").get("runId"), 5.0);
        assertThat(t.agent(p -> "end".equals(p.get("phase")) && "tool".equals(p.get("stream")))
                .getFirst().get("preview")).isEqualTo("User answered: B");
    }

    @Test
    void drainingRejectsNewWork() {
        GatewayService gw = gw(FakeProvider.of());
        gw.shutdown(0.1, null);
        assertThatThrownBy(() -> gw.chatSend(null, Map.of("sessionKey", "k", "text", "x")))
                .isInstanceOf(ProtocolException.class).hasMessageContaining("shutting down");
    }

    @Test
    void configSetModeAndModel() {
        GatewayService gw = gw(FakeProvider.of());
        gw.setProviderFactory(spec -> FakeProvider.of(List.of("x")));
        gw.configSet(Map.of("key", "permissions.mode", "value", "read-only"));
        assertThat(gw.configView().get("permissions")).asString().contains("mode=read_only");
        gw.configSet(Map.of("key", "model.primary", "value", "fake:other"));
        assertThat(gw.getLoop().getConfig().getModel().getPrimary()).isEqualTo("fake:other");
        assertThatThrownBy(() -> gw.configSet(Map.of("key", "permissions.mode", "value", "yolo")))
                .isInstanceOf(ProtocolException.class);
    }
}
