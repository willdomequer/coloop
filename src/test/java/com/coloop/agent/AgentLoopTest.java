package com.coloop.agent;

import static com.coloop.agent.Loops.last;
import static com.coloop.agent.Loops.rc;
import static com.coloop.agent.Loops.run;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.coloop.agent.event.RunEvent;
import com.coloop.agent.model.RunContext;
import com.coloop.agent.service.AgentLoop;
import com.coloop.common.AuthException;
import com.coloop.common.RetryableException;
import com.coloop.config.ColoopConfig;
import com.coloop.llm.model.LlmEvent;
import com.coloop.llm.provider.FakeProvider;
import com.coloop.security.ApprovalRequest;
import com.coloop.tool.core.AbortSignal;

class AgentLoopTest {
    @TempDir
    Path ws;

    static LlmEvent.ToolCall call(String id, String name, Map<String, Object> args) {
        return new LlmEvent.ToolCall(id, name, args);
    }

    @Test
    void simpleText() {
        AgentLoop loop = Loops.loop(ws, FakeProvider.of(List.of("你", "好")));
        RunContext rc = rc(ws);
        List<RunEvent> evs = run(loop, rc, "hi");
        assertThat(evs.getFirst()).isInstanceOf(RunEvent.RunStarted.class);
        assertThat(evs.stream().filter(e -> e instanceof RunEvent.MessageDelta).count()).isEqualTo(2);
        assertThat(last(evs, RunEvent.RunFinished.class).text()).isEqualTo("你好");
        assertThat(rc.getHistory()).hasSize(2);
        assertThat(rc.getTotals().get("runs")).isEqualTo(1L);
    }

    @Test
    void toolCallThenAnswer() throws Exception {
        Files.writeString(ws.resolve("a.txt"), "hello\nworld\n");
        FakeProvider fake = FakeProvider.of(List.of(call("c1", "read_file", Map.of("path", "a.txt"))), List.of("两行"));
        AgentLoop loop = Loops.loop(ws, fake);
        RunContext rc = rc(ws);
        List<RunEvent> evs = run(loop, rc, "读一下");
        RunEvent.ToolFinished tf = last(evs, RunEvent.ToolFinished.class);
        assertThat(tf.ok()).isTrue();
        assertThat(tf.resultPreview()).contains("hello");
        assertThat(last(evs, RunEvent.RunFinished.class).text()).isEqualTo("两行");
        assertThat(rc.getHistory().get(1).get("tool_calls")).isNotNull();
        assertThat(rc.getHistory().get(2).get("role")).isEqualTo("tool");
        // second request sees the tool result
        List<Map<String, Object>> sent = fake.getCalls().get(1).getMessages();
        assertThat(sent.getLast().get("content").toString()).contains("hello");
    }

    @Test
    void toolErrorReturnedToModel() {
        FakeProvider fake = FakeProvider.of(List.of(call("c1", "read_file", Map.of("path", "missing.txt"))), List.of("没有"));
        List<RunEvent> evs = run(Loops.loop(ws, fake), rc(ws), "x");
        assertThat(last(evs, RunEvent.ToolFinished.class).resultPreview()).contains("not found");
        assertThat(last(evs, RunEvent.RunFinished.class)).isNotNull();
    }

    @Test
    void unknownToolAndInvalidArgs() {
        FakeProvider fake = FakeProvider.of(List.of(call("c1", "nope", Map.of()), call("c2", "read_file", Map.of())),
                List.of("ok"));
        List<RunEvent> evs = run(Loops.loop(ws, fake), rc(ws), "x");
        List<RunEvent.ToolFinished> done = evs.stream().filter(e -> e instanceof RunEvent.ToolFinished)
                .map(e -> (RunEvent.ToolFinished) e).toList();
        assertThat(done.get(0).resultPreview()).startsWith("unknown tool: nope");
        assertThat(done.get(1).resultPreview()).contains("invalid arguments").contains("path");
    }

    @Test
    void emptyReplyRetriesOnce() {
        FakeProvider fake = FakeProvider.of(List.of(), List.of("答"));
        List<RunEvent> evs = run(Loops.loop(ws, fake), rc(ws), "x");
        assertThat(last(evs, RunEvent.RunFinished.class).text()).isEqualTo("答");
        FakeProvider twice = FakeProvider.of(List.of(), List.of());
        assertThat(last(run(Loops.loop(ws, twice), rc(ws), "x"), RunEvent.RunFailed.class).error()).contains("empty reply");
    }

    @Test
    void budgetExhausted() {
        ColoopConfig cfg = new ColoopConfig();
        cfg.getAgent().setMaxTurns(2);
        FakeProvider fake = FakeProvider.of(List.of(call("c1", "todo", Map.of())), List.of(call("c2", "todo", Map.of())));
        List<RunEvent> evs = run(Loops.loop(ws, fake, cfg, null), rc(ws), "x");
        assertThat(last(evs, RunEvent.RunFinished.class).text()).contains("budget exhausted");
    }

    @Test
    void retryableThenSuccessAndAuthFails() {
        int[] n = {0};
        com.coloop.llm.provider.Provider flaky = (req, sink) -> {
            if (n[0]++ == 0) {
                throw new RetryableException("503", 503);
            }
            sink.accept(new LlmEvent.TextDelta("ok"));
        };
        assertThat(last(run(Loops.loop(ws, flaky), rc(ws), "x"), RunEvent.RunFinished.class).text()).isEqualTo("ok");
        com.coloop.llm.provider.Provider denied = (req, sink) -> {
            throw new AuthException("401");
        };
        RunEvent.RunFailed f = last(run(Loops.loop(ws, denied), rc(ws), "x"), RunEvent.RunFailed.class);
        assertThat(f.error()).startsWith("authentication error");
        assertThat(f.retryable()).isFalse();
    }

    @Test
    void reasoningForwarded() {
        FakeProvider fake = FakeProvider.of(List.of(new LlmEvent.ReasoningDelta("想"), "答"));
        List<RunEvent> evs = run(Loops.loop(ws, fake), rc(ws), "x");
        assertThat(evs).anyMatch(e -> e instanceof RunEvent.ReasoningDelta r && r.text().equals("想"));
    }

    @Test
    void dangerousCommandNeedsApprovalAndDenialIsReported() throws Exception {
        Files.writeString(ws.resolve("v.txt"), "x");
        AtomicReference<ApprovalRequest> asked = new AtomicReference<>();
        FakeProvider fake = FakeProvider.of(List.of(call("c1", "exec", Map.of("command", "rm v.txt"))), List.of("没删"));
        AgentLoop loop = Loops.loop(ws, fake, new ColoopConfig(), req -> {
            asked.set(req);
            return ApprovalRequest.DENY;
        });
        List<RunEvent> evs = run(loop, rc(ws), "删");
        assertThat(asked.get().command()).isEqualTo("rm v.txt");
        assertThat(asked.get().rule()).isEqualTo("rm");
        assertThat(last(evs, RunEvent.ToolFinished.class).resultPreview()).startsWith("denied by the user");
        assertThat(ws.resolve("v.txt")).exists();
    }

    @Test
    void allowedCommandRunsAndHardlineNeverAsks() throws Exception {
        Files.writeString(ws.resolve("v.txt"), "x");
        int[] asked = {0};
        FakeProvider fake = FakeProvider.of(List.of(call("c1", "exec", Map.of("command", "rm v.txt"))),
                List.of(call("c2", "exec", Map.of("command", "rm -rf /"))), List.of("done"));
        AgentLoop loop = Loops.loop(ws, fake, new ColoopConfig(), req -> {
            asked[0]++;
            return ApprovalRequest.ALLOW_ONCE;
        });
        List<RunEvent> evs = run(loop, rc(ws), "删");
        assertThat(ws.resolve("v.txt")).doesNotExist();
        assertThat(asked[0]).isEqualTo(1);
        assertThat(last(evs, RunEvent.ToolFinished.class).resultPreview()).contains("blocked by safety policy");
    }

    @Test
    void abortMidStreamKeepsPartialReply() {
        FakeProvider slow = new FakeProvider(List.of(List.of("一", "二", "三", "四", "五")), 80);
        AgentLoop loop = Loops.loop(ws, slow);
        RunContext rc = rc(ws);
        AbortSignal abort = new AbortSignal();
        List<RunEvent> evs = run(loop, rc, "数", abort, ev -> {
            if (ev instanceof RunEvent.MessageDelta d && d.text().equals("二")) {
                abort.set();
            }
        });
        assertThat(last(evs, RunEvent.RunAborted.class)).isNotNull();
        assertThat(rc.getHistory().getLast().get("content").toString()).contains("[interrupted by user]");
    }

    @Test
    void abortMidToolKillsCommandAndClosesToolCalls() throws Exception {
        FakeProvider fake = FakeProvider.of(List.of(call("c1", "exec", Map.of("command", "sleep 30"))));
        ColoopConfig cfg = new ColoopConfig();
        cfg.getPermissions().setMode("full");
        AgentLoop loop = Loops.loop(ws, fake, cfg, null);
        RunContext rc = rc(ws);
        rc.setPermissionMode("full");
        AbortSignal abort = new AbortSignal();
        long t0 = System.nanoTime();
        List<RunEvent> evs = run(loop, rc, "睡", abort, ev -> {
            if (ev instanceof RunEvent.ToolStarted) {
                Thread.ofVirtual().start(() -> {
                    try {
                        Thread.sleep(300);
                    } catch (InterruptedException ignored) {
                        // test thread
                    }
                    abort.set();
                });
            }
        });
        assertThat((System.nanoTime() - t0) / 1e9).isLessThan(10);
        assertThat(last(evs, RunEvent.RunAborted.class)).isNotNull();
        assertThat(last(evs, RunEvent.ToolFinished.class).resultPreview()).isEqualTo("aborted by user");
        assertThat(rc.getHistory().getLast().get("role")).isEqualTo("tool");
        // the next run in the same session works
        fake.add(List.of("继续"));
        assertThat(last(run(loop, rc, "再来"), RunEvent.RunFinished.class).text()).isEqualTo("继续");
    }

    @Test
    void steerInjectedBeforeNextModelCall() {
        FakeProvider fake = FakeProvider.of(List.of(call("c1", "todo", Map.of())), List.of("ok"));
        AgentLoop loop = Loops.loop(ws, fake);
        RunContext rc = rc(ws);
        List<RunEvent> evs = run(loop, rc, "开始", null, ev -> {
            if (ev instanceof RunEvent.ToolStarted) {
                rc.getInbox().add("顺便看看 README");
            }
        });
        assertThat(evs).anyMatch(e -> e instanceof RunEvent.SteerApplied s && s.text().contains("README"));
        assertThat(fake.getCalls().get(1).getMessages().getLast().get("content")).isEqualTo("顺便看看 README");
    }

    @Test
    void parallelSafeToolsRunConcurrentlyInOrder() throws Exception {
        for (int i = 0; i < 4; i++) {
            Files.writeString(ws.resolve("f" + i + ".txt"), "file" + i);
        }
        FakeProvider fake = FakeProvider.of(List.of(call("a", "read_file", Map.of("path", "f0.txt")),
                call("b", "read_file", Map.of("path", "f1.txt")), call("c", "read_file", Map.of("path", "f2.txt"))), List.of("ok"));
        RunContext rc = rc(ws);
        run(Loops.loop(ws, fake), rc, "x");
        assertThat(rc.getHistory().subList(2, 5)).extracting(m -> m.get("tool_call_id")).containsExactly("a", "b", "c");
        assertThat(rc.getHistory().get(3).get("content").toString()).contains("file1");
    }
}
