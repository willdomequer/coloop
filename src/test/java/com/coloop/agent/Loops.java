package com.coloop.agent;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import com.coloop.agent.event.RunEvent;
import com.coloop.agent.model.RunContext;
import com.coloop.agent.service.AgentLoop;
import com.coloop.config.ColoopConfig;
import com.coloop.llm.provider.ModelRouter;
import com.coloop.llm.provider.Provider;
import com.coloop.security.ApprovalHandler;
import com.coloop.security.ApprovalService;
import com.coloop.tool.builtin.AgentTools;
import com.coloop.tool.builtin.FileTools;
import com.coloop.tool.builtin.ShellTool;
import com.coloop.tool.core.AbortSignal;
import com.coloop.tool.core.ToolRegistry;

/** Test helpers: a loop over a fake provider with the builtin tools. */
public final class Loops {
    private Loops() {
    }

    public static ToolRegistry builtins() {
        ToolRegistry reg = new ToolRegistry();
        FileTools.all().forEach(reg::register);
        reg.register(new ShellTool());
        AgentTools.all().forEach(reg::register);
        return reg;
    }

    public static AgentLoop loop(Path ws, Provider provider) {
        return loop(ws, provider, new ColoopConfig(), null);
    }

    public static AgentLoop loop(Path ws, Provider provider, ColoopConfig cfg, ApprovalHandler handler) {
        ModelRouter router = new ModelRouter(java.util.Map.entry("fake:m", provider), List.of(), 2, 0);
        return new AgentLoop(router, builtins(), ws, cfg, null, new ApprovalService(handler, 5, List.of(), null), null, null);
    }

    public static RunContext rc(Path ws) {
        return RunContext.builder().sessionId("s1").workspace(ws).build();
    }

    public static List<RunEvent> run(AgentLoop loop, RunContext rc, String text) {
        return run(loop, rc, text, null, e -> { });
    }

    public static List<RunEvent> run(AgentLoop loop, RunContext rc, String text, AbortSignal abort, Consumer<RunEvent> tap) {
        List<RunEvent> events = new ArrayList<>();
        loop.run(rc, text, abort, ev -> {
            events.add(ev);
            tap.accept(ev);
        });
        return events;
    }

    @SuppressWarnings("unchecked")
    public static <T extends RunEvent> T last(List<RunEvent> events, Class<T> type) {
        for (int i = events.size() - 1; i >= 0; i--) {
            if (type.isInstance(events.get(i))) {
                return (T) events.get(i);
            }
        }
        return null;
    }
}
