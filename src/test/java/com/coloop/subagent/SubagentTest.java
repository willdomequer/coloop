package com.coloop.subagent;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Function;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;

import com.coloop.TestContext;
import com.coloop.agent.Loops;
import com.coloop.agent.event.RunEvent;
import com.coloop.agent.model.RunContext;
import com.coloop.agent.service.AgentLoop;
import com.coloop.config.ColoopConfig;
import com.coloop.llm.model.ChatRequest;
import com.coloop.llm.model.LlmEvent;
import com.coloop.llm.provider.ModelRouter;
import com.coloop.llm.provider.Provider;
import com.coloop.security.ApprovalHandler;
import com.coloop.security.ApprovalService;
import com.coloop.security.PermissionPolicy;
import com.coloop.session.model.SessionEntity;
import com.coloop.session.service.SessionService;
import com.coloop.tool.core.ToolContext;
import com.coloop.tool.core.ToolRegistry;
import com.coloop.tool.core.ToolServices;

class SubagentTest extends TestContext {
    @Autowired
    SessionService sessions;
    @TempDir
    Path ws;

    /** Answers by inspecting the request (parent vs. child), so parallel children don't race a shared script. */
    static class Routed implements Provider {
        final Function<ChatRequest, List<Object>> handler;
        final long delayMs;
        final List<ChatRequest> calls = new CopyOnWriteArrayList<>();

        Routed(Function<ChatRequest, List<Object>> handler, long delayMs) {
            this.handler = handler;
            this.delayMs = delayMs;
        }

        @Override
        public void stream(ChatRequest req, Consumer<LlmEvent> sink) {
            calls.add(req);
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new com.coloop.common.AbortedException();
            }
            for (Object o : handler.apply(req)) {
                sink.accept(o instanceof String s ? new LlmEvent.TextDelta(s) : (LlmEvent) o);
            }
            sink.accept(new LlmEvent.StreamEnd("stop"));
        }
    }

    static boolean isChild(ChatRequest req) {
        return String.valueOf(req.getMessages().getFirst().get("content")).contains("You are a sub-agent");
    }

    static boolean hasResult(ChatRequest req) {
        return req.getMessages().stream().anyMatch(m -> "tool".equals(m.get("role")));
    }

    static String lastContent(ChatRequest req) {
        return String.valueOf(req.getMessages().getLast().get("content"));
    }

    static List<String> toolNames(ChatRequest req) {
        List<String> out = new ArrayList<>();
        for (Map<String, Object> t : req.getTools() == null ? List.<Map<String, Object>>of() : req.getTools()) {
            out.add(String.valueOf(((Map<?, ?>) t.get("function")).get("name")));
        }
        return out;
    }

    static LlmEvent.ToolCall delegate(String id, List<String> tasks, String context) {
        return new LlmEvent.ToolCall(id, "delegate_task", context == null ? Map.of("tasks", tasks)
                : Map.of("tasks", tasks, "context", context));
    }

    AgentLoop loop(Path workspace, Provider p, SubagentService mgr, boolean store, ApprovalHandler approve) {
        ToolRegistry reg = Loops.builtins();
        reg.register(new DelegateTaskTool());
        AgentLoop loop = new AgentLoop(new ModelRouter(Map.entry("fake:m", p), List.of(), 1, 0), reg, workspace,
                new ColoopConfig(), store ? sessions : null, new ApprovalService(approve, 5, List.of(), null), null, null);
        loop.provide(SubagentService.class, mgr);
        return loop;
    }

    static SubagentService mgr(int depth, int parallel, int global, double timeoutS) {
        return new SubagentService(depth, parallel, global, 20, timeoutS);
    }

    RunContext rc(String sid) {
        return RunContext.builder().sessionId(sid).workspace(ws).build();
    }

    @Test
    void delegateRunsChildrenIsolatedAndReturnsInOrder() {
        Routed p = new Routed(req -> {
            if (isChild(req)) {
                return List.of("result for " + lastContent(req).lines().findFirst().orElse(""));
            }
            return hasResult(req) ? List.of("all done") : List.of(delegate("d1", List.of("count A", "count B"), "dir=/x"));
        }, 0);
        AgentLoop loop = loop(ws, p, mgr(2, 3, 8, 30), true, null);
        List<RunEvent> evs = Loops.run(loop, rc("p2"), "do both");
        RunEvent.ToolFinished tf = Loops.last(evs, RunEvent.ToolFinished.class);
        assertThat(tf.resultPreview()).contains("Sub-task 1 [ok] count A").contains("Sub-task 2 [ok]")
                .contains("result for count A");
        assertThat(Loops.last(evs, RunEvent.RunFinished.class).text()).isEqualTo("all done");
        List<ChatRequest> children = p.calls.stream().filter(SubagentTest::isChild).toList();
        assertThat(children).hasSize(2);
        for (ChatRequest r : children) { // no parent history leaks into a child
            assertThat(r.getMessages()).noneMatch(m -> "do both".equals(m.get("content")));
            assertThat(lastContent(r)).contains("Context from the parent agent:\ndir=/x");
        }
        List<SessionEntity> subs = sessions.listRecent(100, ws).stream().filter(s -> s.getId().startsWith("sub-")).toList();
        assertThat(subs).hasSize(2).allMatch(s -> "subagent".equals(s.getKind()) && "parent:p2".equals(s.getKey()));
    }

    @Test
    void childEventsAreForwardedWithParentMeta() {
        Routed p = new Routed(req -> isChild(req) ? List.of("child says hi")
                : hasResult(req) ? List.of("ok") : List.of(delegate("d1", List.of("t1"), null)), 0);
        List<RunEvent> evs = Loops.run(loop(ws, p, mgr(2, 3, 8, 30), false, null), rc("p"), "go");
        List<RunEvent.SubagentEvent> subs = evs.stream().filter(e -> e instanceof RunEvent.SubagentEvent)
                .map(e -> (RunEvent.SubagentEvent) e).toList();
        assertThat(subs.stream().map(e -> e.event().kind()).toList())
                .contains("run_started", "message_delta", "run_finished");
        Map<String, Object> meta = subs.getFirst().meta();
        assertThat(meta).containsEntry("depth", 1).containsEntry("task_index", 0)
                .containsEntry("parent_run_id", subs.getFirst().runId());
        List<String> kinds = evs.stream().map(RunEvent::kind).toList();
        assertThat(kinds.indexOf("tool_started")).isLessThan(kinds.indexOf("subagent_event"));
        assertThat(kinds.indexOf("subagent_event")).isLessThan(kinds.indexOf("tool_finished"));
    }

    @Test
    void depthLimitRemovesDelegateAtMaxDepth() {
        List<Map.Entry<String, List<String>>> seen = new CopyOnWriteArrayList<>();
        Routed p = new Routed(req -> {
            if (isChild(req)) {
                String task = req.getMessages().stream().filter(m -> "user".equals(m.get("role")))
                        .map(m -> String.valueOf(m.get("content"))).findFirst().orElse("");
                List<String> names = toolNames(req);
                seen.add(Map.entry(task, names));
                return names.contains("delegate_task") && !hasResult(req)
                        ? List.of(delegate("d2", List.of("grandchild"), null)) : List.of("leaf");
            }
            return hasResult(req) ? List.of("root done") : List.of(delegate("d1", List.of("child"), null));
        }, 0);
        List<RunEvent> evs = Loops.run(loop(ws, p, mgr(2, 3, 8, 30), false, null), rc("p"), "go");
        assertThat(Loops.last(evs, RunEvent.RunFinished.class).text()).isEqualTo("root done");
        List<List<String>> child = seen.stream().filter(e -> e.getKey().startsWith("child")).map(Map.Entry::getValue).toList();
        List<List<String>> grand = seen.stream().filter(e -> e.getKey().startsWith("grandchild")).map(Map.Entry::getValue).toList();
        assertThat(child).isNotEmpty().allMatch(n -> n.contains("delegate_task"));
        assertThat(grand).isNotEmpty().allMatch(n -> !n.contains("delegate_task") && !n.contains("clarify"));
        assertThat(evs.stream().filter(e -> e instanceof RunEvent.SubagentEvent)
                .map(e -> ((RunEvent.SubagentEvent) e).meta().get("depth")).distinct().toList()).containsExactly(1);
    }

    @Test
    void parallelAndGlobalCaps() throws Exception {
        Function<ChatRequest, List<Object>> h = req -> isChild(req) ? List.of("x")
                : hasResult(req) ? List.of("done")
                : List.of(delegate("d1", java.util.stream.IntStream.range(0, 7).mapToObj(i -> "t" + i).toList(), null));
        SubagentService m1 = mgr(2, 3, 8, 30);
        List<RunEvent> evs = Loops.run(loop(ws, new Routed(h, 50), m1, false, null), rc("p"), "go");
        assertThat(Loops.last(evs, RunEvent.RunFinished.class).text()).isEqualTo("done");
        assertThat(m1.getPeak()).isEqualTo(3); // never more than maxParallel per call
        SubagentService m2 = mgr(2, 4, 2, 30);
        Loops.run(loop(ws, new Routed(h, 50), m2, false, null), rc("p"), "go");
        assertThat(m2.getPeak()).isEqualTo(2); // global cap wins
    }

    @Test
    void childPermissionIsNarrowedAndTimeout() throws Exception {
        Files.writeString(ws.resolve("v.txt"), "x");
        Routed p = new Routed(req -> {
            if (isChild(req)) {
                return hasResult(req) ? List.of("could not list")
                        : List.of(new LlmEvent.ToolCall("c1", "exec", Map.of("command", "ls")));
            }
            return hasResult(req) ? List.of("done") : List.of(delegate("d1", List.of("list files"), null));
        }, 0);
        List<String> asked = new CopyOnWriteArrayList<>();
        AgentLoop loop = loop(ws, p, mgr(2, 3, 8, 30), false, req -> {
            asked.add(req.command());
            return "deny";
        });
        RunContext rc = RunContext.builder().sessionId("p").workspace(ws).permissionMode("full").build();
        Loops.run(loop, rc, "go");
        assertThat(asked).containsExactly("ls"); // parent is `full`, child runs at `ask` → even `ls` needs approval
        assertThat(PermissionPolicy.stricter("full", "ask")).isEqualTo("ask");
        assertThat(PermissionPolicy.stricter("read_only", "ask")).isEqualTo("read_only");

        Routed slow = new Routed(req -> isChild(req) ? List.of("late")
                : hasResult(req) ? List.of("parent continues") : List.of(delegate("d1", List.of("slow"), null)), 0) {
            @Override
            public void stream(ChatRequest req, Consumer<LlmEvent> sink) {
                if (isChild(req)) {
                    try {
                        Thread.sleep(2000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new com.coloop.common.AbortedException();
                    }
                }
                super.stream(req, sink);
            }
        };
        List<RunEvent> evs = Loops.run(loop(ws, slow, mgr(2, 3, 8, 0.2), false, null), rc("p"), "go");
        assertThat(Loops.last(evs, RunEvent.ToolFinished.class).resultPreview()).contains("FAILED").contains("timed out");
        assertThat(Loops.last(evs, RunEvent.RunFinished.class).text()).isEqualTo("parent continues");
    }

    @Test
    void delegateRefusedAtMaxDepthDirectly() {
        SubagentService m = mgr(1, 3, 8, 30);
        AgentLoop loop = loop(ws, new Routed(r -> List.of("x"), 0), m, false, null);
        ToolContext ctx = ToolContext.builder().runId("r").sessionId("s").workspace(ws).services(ToolServices.builder()
                .service(SubagentService.class, m).service(AgentLoop.class, loop).depth(1).build()).build();
        DelegateTaskTool.Args a = new DelegateTaskTool.Args();
        a.setTasks(List.of("x"));
        assertThat(new DelegateTaskTool().call(ctx, a)).contains("maximum delegation depth");
    }

    @Test
    void rootSessionFollowsNestedChildren() {
        SubagentService m = mgr(3, 3, 8, 30);
        List<String> roots = new CopyOnWriteArrayList<>();
        Routed p = new Routed(req -> {
            if (isChild(req)) {
                return hasResult(req) ? List.of("leaf") : List.of(new LlmEvent.ToolCall("c1", "exec", Map.of("command", "ls")));
            }
            return hasResult(req) ? List.of("done") : List.of(delegate("d1", List.of("t"), null));
        }, 0);
        Loops.run(loop(ws, p, m, false, req -> {
            roots.add(m.rootSession(req.sessionId()));
            return "allow_once";
        }), rc("top"), "go");
        assertThat(roots).containsExactly("top"); // approvals for a child surface in the user's session
    }
}
