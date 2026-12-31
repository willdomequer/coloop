package com.coloop.subagent;

import java.util.ArrayList;
import java.util.List;

import com.coloop.agent.service.AgentLoop;
import com.coloop.common.Texts;
import com.coloop.tool.core.Capability;
import com.coloop.tool.core.Param;
import com.coloop.tool.core.Tool;
import com.coloop.tool.core.ToolContext;
import com.coloop.tool.core.ToolSpec;

import lombok.Data;

/** delegate_task: parallel isolated sub-agents; returns each one's final result. */
public final class DelegateTaskTool implements Tool<DelegateTaskTool.Args> {
    @Data
    public static class Args {
        @Param(value = "independent, self-contained tasks; each runs in its own sub-agent", required = true, min = 1, max = 8)
        private List<String> tasks = new ArrayList<>();
        @Param("optional shared context (facts, paths) every sub-agent needs")
        private String context = "";
        @Param("optional model override for the sub-agents")
        private String model;
    }

    public ToolSpec spec() {
        return ToolSpec.builder().name("delegate_task").argsType(Args.class).capability(Capability.AGENT)
                .parallelSafe(false).timeoutS(3600).maxResultChars(40_000)
                .description("Delegate independent sub-tasks to isolated sub-agents that run in parallel (each has its "
                        + "own context and tools, no access to this conversation). Use for parallel research / "
                        + "multi-file work; give each task everything it needs. Returns each sub-agent's final result.")
                .build();
    }

    public String call(ToolContext ctx, Args a) {
        SubagentService mgr = ctx.services().get(SubagentService.class);
        AgentLoop parent = ctx.services().get(AgentLoop.class);
        if (mgr == null || parent == null) {
            return "error: sub-agents are not available";
        }
        if (ctx.services().getDepth() >= mgr.getMaxDepth()) {
            return "error: maximum delegation depth (" + mgr.getMaxDepth() + ") reached; do the task yourself";
        }
        List<String> tasks = a.getTasks().stream().filter(t -> t != null && !t.isBlank()).toList();
        List<SubagentService.SubResult> results = mgr.runMany(parent, ctx, tasks, a.getContext(), a.getModel());
        List<String> out = new ArrayList<>();
        for (int i = 0; i < results.size(); i++) {
            SubagentService.SubResult r = results.get(i);
            out.add("## Sub-task " + (i + 1) + " [" + (r.ok() ? "ok" : "FAILED") + "] " + Texts.truncate(r.task(), 100)
                    + "\n(session " + Texts.truncate(r.sessionId(), 16) + " · " + r.turns() + " turns)\n" + r.summary());
        }
        return String.join("\n\n", out);
    }
}
