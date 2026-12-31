package com.coloop.tool.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.coloop.common.AbortedException;
import com.coloop.common.Json;
import com.coloop.plugin.HookBus;
import com.coloop.security.ApprovalService;

import lombok.Setter;

/**
 * Runs a batch of tool calls: parallel-safe tools concurrently (bounded), the rest sequentially; results keep
 * call order. Arguments are validated, plugin hooks applied, approvals asked, timeouts enforced, output truncated.
 */
public class ToolExecutor {
    static final String TRUNCATION_NOTE = "\n… [truncated]";

    public record Call(String id, String name, Map<String, Object> arguments) {
    }

    private final ToolRegistry registry;
    private final ApprovalService approvals;
    @Setter
    private volatile HookBus hooks;
    private final double defaultTimeoutS;
    private final int maxParallel;

    public ToolExecutor(ToolRegistry registry, ApprovalService approvals) {
        this(registry, approvals, 300.0, 8);
    }

    public ToolExecutor(ToolRegistry registry, ApprovalService approvals, double defaultTimeoutS, int maxParallel) {
        this.registry = registry;
        this.approvals = approvals;
        this.defaultTimeoutS = defaultTimeoutS;
        this.maxParallel = maxParallel;
    }

    /** Execute a batch; throws {@link AbortedException} when the run is aborted while tools are running. */
    public List<ToolResult> runBatch(List<Call> calls, ToolContext ctx) {
        ToolResult[] results = new ToolResult[calls.size()];
        List<Integer> parallel = new ArrayList<>();
        for (int i = 0; i < calls.size(); i++) {
            Tool<?> t = registry.get(calls.get(i).name());
            if (t != null && t.spec().isParallelSafe() && !t.spec().isInteractive()) {
                parallel.add(i);
            } else {
                results[i] = runOne(calls.get(i), ctx);
            }
        }
        if (!parallel.isEmpty()) {
            Semaphore sem = new Semaphore(maxParallel);
            try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<?>> futures = new ArrayList<>();
                for (int i : parallel) {
                    futures.add(exec.submit(() -> {
                        sem.acquireUninterruptibly();
                        try {
                            results[i] = runOne(calls.get(i), ctx);
                        } finally {
                            sem.release();
                        }
                    }));
                }
                for (Future<?> f : futures) {
                    try {
                        f.get();
                    } catch (InterruptedException e) {
                        futures.forEach(x -> x.cancel(true));
                        Thread.currentThread().interrupt();
                        throw new AbortedException();
                    } catch (ExecutionException e) {
                        if (e.getCause() instanceof AbortedException a) {
                            throw a;
                        }
                    }
                }
            }
        }
        if (ctx.getAbort() != null && ctx.getAbort().isSet()) {
            throw new AbortedException();
        }
        return List.of(results);
    }

    private ToolResult runOne(Call call, ToolContext ctx) {
        long[] start = {System.nanoTime()};
        ToolResult r = runInner(call, ctx, start);
        return r.withDuration((System.nanoTime() - start[0]) / 1_000_000);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private ToolResult runInner(Call call, ToolContext ctx, long[] start) {
        String callId = call.id() == null ? "" : call.id();
        Tool tool = registry.get(call.name());
        if (tool == null) {
            return new ToolResult(callId, false, "unknown tool: " + call.name() + ". Available: "
                    + String.join(", ", registry.names()), 0);
        }
        ToolSpec spec = tool.spec();
        Map<String, Object> argMap = call.arguments() == null ? Map.of() : call.arguments();
        Object args;
        try {
            args = bind(spec, argMap);
        } catch (IllegalArgumentException e) {
            return new ToolResult(callId, false, "invalid arguments: " + e.getMessage(), 0);
        }
        HookBus hb = hooks;
        if (hb != null && hb.has("before_tool_call")) {
            for (HookBus.Result r : hb.call("before_tool_call", spec.getName(), Json.convert(args, Map.class), ctx)) {
                if (Boolean.TRUE.equals(r.value().get("block"))) {
                    return new ToolResult(callId, false, "blocked by plugin " + r.owner() + ": "
                            + r.value().getOrDefault("reason", "no reason given"), 0);
                }
                if (r.value().get("args") instanceof Map<?, ?> m) {
                    try {
                        args = bind(spec, (Map<String, Object>) m);
                    } catch (IllegalArgumentException e) {
                        return new ToolResult(callId, false, "plugin " + r.owner() + " produced invalid arguments: "
                                + e.getMessage(), 0);
                    }
                }
            }
        }
        if (approvals != null) {
            ApprovalService.Outcome outcome = approvals.authorize(spec, Json.convert(args, Map.class), ctx, callId);
            if (!outcome.allowed()) {
                return new ToolResult(callId, false, outcome.message(), 0);
            }
            start[0] = System.nanoTime(); // human time is not tool time
        }
        double timeout = spec.getTimeoutS() > 0 ? Math.min(spec.getTimeoutS(), defaultTimeoutS) : defaultTimeoutS;
        Object boundArgs = args;
        ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor();
        Future<String> f = exec.submit(() -> {
            AutoCloseable reg = ctx.getAbort() != null ? ctx.getAbort().enter() : null;
            try {
                return tool.call(ctx, boundArgs);
            } finally {
                if (reg != null) {
                    reg.close();
                }
            }
        });
        try {
            String content = f.get((long) (timeout * 1000), TimeUnit.MILLISECONDS);
            content = content == null ? "" : content;
            if (hb != null && hb.has("after_tool_call")) {
                for (HookBus.Result r : hb.call("after_tool_call", spec.getName(), Json.convert(boundArgs, Map.class),
                        content, true, ctx)) {
                    if (r.value().get("result") instanceof String s) {
                        content = s;
                    }
                }
            }
            return new ToolResult(callId, true, truncate(content, spec.getMaxResultChars()), 0);
        } catch (TimeoutException e) {
            f.cancel(true);
            return new ToolResult(callId, false, "tool timeout after " + fmt(timeout) + "s: " + spec.getName(), 0);
        } catch (InterruptedException e) {
            f.cancel(true);
            Thread.currentThread().interrupt();
            throw new AbortedException();
        } catch (ExecutionException e) {
            Throwable c = e.getCause();
            if (c instanceof AbortedException a) {
                throw a;
            }
            if (c instanceof InterruptedException && ctx.getAbort() != null && ctx.getAbort().isSet()) {
                throw new AbortedException();
            }
            return new ToolResult(callId, false, "error: " + c.getClass().getSimpleName() + ": " + c.getMessage(), 0);
        } finally {
            exec.shutdownNow();
        }
    }

    static Object bind(ToolSpec spec, Map<String, Object> args) {
        Object bound;
        try {
            bound = Json.MAPPER.convertValue(args, spec.getArgsType());
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(e.getMessage() == null ? e.toString() : e.getMessage().split("\n")[0]);
        }
        String err = Schemas.validate(bound);
        if (err != null) {
            throw new IllegalArgumentException(err);
        }
        return bound;
    }

    static String truncate(String content, int limit) {
        if (limit <= 0 || content.length() <= limit) {
            return content;
        }
        return content.substring(0, Math.max(0, limit - TRUNCATION_NOTE.length())) + TRUNCATION_NOTE;
    }

    private static String fmt(double d) {
        return d == Math.floor(d) ? String.valueOf((long) d) : String.valueOf(d);
    }
}
