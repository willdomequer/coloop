package com.coloop.plugin;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import lombok.extern.slf4j.Slf4j;

/** 插件在固定节点观察或干预。hook 失败绝不会中断 run。 */
@Slf4j
public class HookBus {
    /**
     * 可用的 hook 及其参数 → 返回值：
     * before_model_resolve(ctx) → {model}; before_prompt_build(ctx) → {prepend|append};
     * before_tool_call(tool, args, ctx) → {block, reason} | {args}; after_tool_call(tool, args, result, ok, ctx) →
     * {result}; message_received / message_sending(text, ctx) → {text} | {cancel}; agent_end(summary, ctx);
     * session_start, session_end, gateway_start, gateway_stop.
     */
    public static final List<String> HOOKS = List.of("before_model_resolve", "before_prompt_build", "before_tool_call",
            "after_tool_call", "message_received", "message_sending", "agent_end", "session_start", "session_end",
            "gateway_start", "gateway_stop");

    /** hook 处理器；返回 null 表示“不干预”，否则返回结果 map。 */
    @FunctionalInterface
    public interface Handler {
        Map<String, Object> call(Object... args) throws Exception;
    }

    public record Result(String owner, Map<String, Object> value) {
    }

    private record Entry(String owner, Handler fn) {
    }

    private final Map<String, List<Entry>> hooks = new ConcurrentHashMap<>();
    private final List<String> errors = new CopyOnWriteArrayList<>();

    public void on(String name, Handler fn, String owner) {
        if (!HOOKS.contains(name)) {
            throw new IllegalArgumentException("unknown hook '" + name + "'; available: " + String.join(", ", HOOKS));
        }
        hooks.computeIfAbsent(name, k -> new CopyOnWriteArrayList<>()).add(new Entry(owner, fn));
    }

    public boolean has(String name) {
        List<Entry> l = hooks.get(name);
        return l != null && !l.isEmpty();
    }

    public int count() {
        return hooks.values().stream().mapToInt(List::size).sum();
    }

    public List<String> errors() {
        return List.copyOf(errors);
    }

    /** 执行所有处理器；非 null 结果连同其所属插件一起返回。异常只记录日志，不抛出。 */
    public List<Result> call(String name, Object... args) {
        List<Result> out = new ArrayList<>();
        for (Entry e : hooks.getOrDefault(name, List.of())) {
            try {
                Map<String, Object> r = e.fn().call(args);
                if (r != null) {
                    out.add(new Result(e.owner(), r));
                }
            } catch (Exception ex) {
                String msg = "hook " + name + " of plugin " + e.owner() + " failed: " + ex.getClass().getSimpleName()
                        + ": " + ex.getMessage();
                log.warn(msg);
                errors.add(msg);
            }
        }
        return out;
    }
}
