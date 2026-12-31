package com.coloop.subagent;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

import com.coloop.agent.event.RunEvent;
import com.coloop.agent.model.RunContext;
import com.coloop.agent.service.AgentLoop;
import com.coloop.common.AbortedException;
import com.coloop.common.Texts;
import com.coloop.security.PermissionPolicy;
import com.coloop.tool.core.ToolContext;
import com.coloop.tool.core.ToolRegistry;

import lombok.Getter;

/**
 * Runs isolated child agents. Each child gets its own session ({@code kind=subagent}), an empty history, its own
 * budget, and shares the parent's router, storage, memory and approval service, but:
 * <ul>
 *   <li>its permission mode is the stricter of the parent's and {@code ask}</li>
 *   <li>at the last allowed depth {@code delegate_task} is removed (no unbounded recursion); {@code clarify} too</li>
 *   <li>≤ maxParallel children per call, ≤ maxGlobal process-wide, timeoutS each</li>
 * </ul>
 */
public class SubagentService {
    public record SubResult(String task, boolean ok, String summary, String sessionId, int turns, int inputTokens,
                            int outputTokens) {
    }

    @Getter
    private final int maxDepth;
    private final int maxParallel;
    private final int maxTurns;
    private final double timeoutS;
    private final String childModeCap;
    private final Semaphore global;
    private final AtomicInteger active = new AtomicInteger();
    @Getter
    private volatile int peak;
    /** child session → parent session */
    private final Map<String, String> parents = new ConcurrentHashMap<>();

    public SubagentService(int maxDepth, int maxParallel, int maxGlobal, int maxTurns, double timeoutS) {
        this.maxDepth = maxDepth;
        this.maxParallel = maxParallel;
        this.maxTurns = maxTurns;
        this.timeoutS = timeoutS;
        this.childModeCap = "ask";
        this.global = new Semaphore(maxGlobal);
    }

    /** The top-level session a (possibly nested) sub-agent works for — where approvals must surface. */
    public String rootSession(String sessionId) {
        Set<String> seen = new HashSet<>();
        String s = sessionId;
        while (parents.containsKey(s) && seen.add(s)) {
            s = parents.get(s);
        }
        return s;
    }

    ToolRegistry childRegistry(ToolRegistry parent, int depth) {
        ToolRegistry reg = new ToolRegistry();
        for (String name : parent.names()) {
            if ("delegate_task".equals(name) && depth >= maxDepth) {
                continue;
            }
            if ("clarify".equals(name)) { // nobody is there to answer a child's question
                continue;
            }
            reg.register(parent.get(name));
        }
        return reg;
    }

    public List<SubResult> runMany(AgentLoop parent, ToolContext ctx, List<String> tasks, String context, String model) {
        int depth = ctx.services().getDepth() + 1;
        Semaphore sem = new Semaphore(maxParallel);
        try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<SubResult>> futures = new ArrayList<>();
            for (int i = 0; i < tasks.size(); i++) {
                int index = i;
                String task = tasks.get(i);
                futures.add(exec.submit(() -> {
                    sem.acquire();
                    global.acquire();
                    int now = active.incrementAndGet();
                    synchronized (this) {
                        peak = Math.max(peak, now);
                    }
                    try {
                        return runChild(parent, ctx, task, context, model, depth, index);
                    } finally {
                        active.decrementAndGet();
                        global.release();
                        sem.release();
                    }
                }));
            }
            List<SubResult> out = new ArrayList<>();
            for (Future<SubResult> f : futures) {
                try {
                    out.add(f.get());
                } catch (InterruptedException e) {
                    futures.forEach(x -> x.cancel(true));
                    Thread.currentThread().interrupt();
                    throw new AbortedException();
                } catch (ExecutionException e) {
                    if (e.getCause() instanceof AbortedException a) {
                        throw a;
                    }
                    out.add(new SubResult("", false, "failed: " + e.getCause(), "", 0, 0, 0));
                }
            }
            return out;
        }
    }

    SubResult runChild(AgentLoop parent, ToolContext ctx, String task, String context, String model, int depth,
                       int index) {
        AgentLoop child = new AgentLoop(parent.getRouter(), childRegistry(parent.getRegistry(), depth),
                parent.getWorkspace(), parent.getConfig(), parent.getStore(), parent.getApprovals(), parent.getMemory(),
                parent.getSkills());
        child.setMeter(parent.getMeter()); // usage rolls up into the parent's totals
        child.setHooks(parent.getHooks());
        child.setDepth(depth);
        child.getExtraServices().putAll(parent.getExtraServices());
        child.getPromptBuilder().setExtraContext("# Sub-agent\nYou are a sub-agent working on ONE delegated task for a "
                + "parent agent. Do the task with your tools, then reply with a concise, self-contained result (facts, "
                + "file paths, numbers). Nobody will read your intermediate text; nobody can answer questions.");
        String sid = "sub-" + Texts.shortId(12);
        parents.put(sid, ctx.getSessionId());
        if (child.getStore() != null) {
            child.getStore().ensureSession(sid, parent.getWorkspace(), "↳ " + Texts.truncate(task, 50), "main",
                    "parent:" + ctx.getSessionId(), "subagent");
        }
        RunContext rc = RunContext.builder().sessionId(sid).workspace(parent.getWorkspace())
                .permissionMode(PermissionPolicy.stricter(ctx.getPermissionMode(), childModeCap)).maxTurns(maxTurns)
                .modelOverride(model).build();
        String prompt = context == null || context.isBlank() ? task : task + "\n\nContext from the parent agent:\n" + context;
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("parent_run_id", ctx.getRunId());
        meta.put("depth", depth);
        meta.put("task_index", index);
        meta.put("task", Texts.truncate(task, 80));
        meta.put("session_id", sid);
        String[] summary = {""};
        boolean[] ok = {false};
        Map<String, Object>[] usage = new Map[]{Map.of()};
        Thread worker = Thread.ofVirtual().start(() -> child.run(rc, prompt, ctx.getAbort(), ev -> {
            if (ctx.services().getEmit() != null) {
                ctx.services().getEmit().accept(ev, meta);
            }
            if (ev instanceof RunEvent.RunFinished f) {
                ok[0] = true;
                summary[0] = f.text();
                usage[0] = f.usage();
            } else if (ev instanceof RunEvent.RunFailed f) {
                summary[0] = "failed: " + f.error();
            } else if (ev instanceof RunEvent.RunAborted) {
                summary[0] = "aborted";
            }
        }));
        try {
            if (!worker.join(Duration.ofMillis((long) (timeoutS * 1000)))) {
                worker.interrupt();
                summary[0] = "timed out after " + Math.round(timeoutS) + "s";
                ok[0] = false;
            }
        } catch (InterruptedException e) {
            worker.interrupt();
            Thread.currentThread().interrupt();
            throw new AbortedException();
        }
        return new SubResult(task, ok[0], summary[0], sid, num(usage[0].get("turns")), num(usage[0].get("input_tokens")),
                num(usage[0].get("output_tokens")));
    }

    private static int num(Object o) {
        return o instanceof Number n ? n.intValue() : 0;
    }
}
