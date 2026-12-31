package com.coloop.gateway.protocol;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.coloop.agent.event.RunEvent;

/**
 * Gateway wire protocol v1: JSON text frames {@code req} / {@code res} / {@code event}. Field names are identical to
 * the Python edition, so the Vue console and {@code coloop chat --remote} work unchanged.
 */
public final class Protocol {
    public static final int VERSION = 1;
    public static final String SERVER = "coloop";
    public static final List<String> QUEUE_MODES = List.of("followup", "steer", "collect", "interrupt");
    public static final List<String> METHODS = List.of(
            "connect", "health", "status",
            "chat.send", "chat.abort", "chat.history", "chat.flush",
            "sessions.list", "sessions.create", "sessions.subscribe", "sessions.reset", "sessions.delete",
            "sessions.compact",
            "agent.wait",
            "approval.respond", "approval.list_pending", "clarify.respond",
            "config.get", "config.set", "models.list",
            "skills.list", "skills.view", "memory.list", "memory.search",
            "cron.list", "cron.add", "cron.remove", "cron.toggle", "cron.run", "cron.logs",
            "plugins.list", "channels.list", "channels.pair");
    public static final List<String> EVENTS = List.of("agent", "approval", "clarify", "compaction", "session",
            "presence", "gateway", "cron");

    private Protocol() {
    }

    public static Map<String, Object> resOk(String id, Object payload) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("type", "res");
        f.put("id", id);
        f.put("ok", true);
        f.put("payload", payload != null ? payload : Map.of());
        return f;
    }

    public static Map<String, Object> resErr(String id, String code, String message) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("type", "res");
        f.put("id", id);
        f.put("ok", false);
        f.put("error", Map.of("code", code, "message", message == null ? "" : message));
        return f;
    }

    public static Map<String, Object> event(String event, Map<String, Object> payload, long seq) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("type", "event");
        f.put("event", event);
        f.put("seq", seq);
        f.put("payload", payload);
        return f;
    }

    /** A RunEvent → (event name, payload). */
    public static Map.Entry<String, Map<String, Object>> agentPayload(RunEvent ev, String sessionKey) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("runId", ev.runId());
        p.put("sessionKey", sessionKey);
        switch (ev) {
            case RunEvent.SubagentEvent s -> {
                Map<String, Object> child = new LinkedHashMap<>(agentPayload(s.event(), sessionKey).getValue());
                child.remove("sessionKey");
                p.put("stream", "subagent");
                p.put("depth", s.meta().getOrDefault("depth", 1));
                p.put("taskIndex", s.meta().getOrDefault("task_index", 0));
                p.put("task", s.meta().getOrDefault("task", ""));
                p.put("childSession", s.meta().getOrDefault("session_id", ""));
                p.put("child", child);
            }
            case RunEvent.RunStarted r -> {
                p.put("stream", "lifecycle");
                p.put("phase", "start");
            }
            case RunEvent.MessageDelta d -> {
                p.put("stream", "assistant");
                p.put("delta", d.text());
            }
            case RunEvent.ReasoningDelta d -> {
                p.put("stream", "reasoning");
                p.put("delta", d.text());
            }
            case RunEvent.ToolStarted t -> {
                p.put("stream", "tool");
                p.put("phase", "start");
                p.put("callId", t.callId());
                p.put("name", t.name());
                p.put("args", t.argsSummary());
            }
            case RunEvent.ToolFinished t -> {
                p.put("stream", "tool");
                p.put("phase", "end");
                p.put("callId", t.callId());
                p.put("ok", t.ok());
                p.put("preview", t.resultPreview());
                p.put("durationMs", t.durationMs());
            }
            case RunEvent.SteerApplied s -> {
                p.put("stream", "steer");
                p.put("text", s.text());
            }
            case RunEvent.ContextCompacted c -> {
                p.put("beforeTokens", c.beforeTokens());
                p.put("afterTokens", c.afterTokens());
                return Map.entry("compaction", p);
            }
            case RunEvent.RunFinished f -> {
                p.put("stream", "lifecycle");
                p.put("phase", "end");
                p.put("text", f.text());
                p.put("usage", f.usage());
            }
            case RunEvent.RunFailed f -> {
                p.put("stream", "lifecycle");
                p.put("phase", "error");
                p.put("error", f.error());
                p.put("retryable", f.retryable());
            }
            case RunEvent.RunAborted a -> {
                p.put("stream", "lifecycle");
                p.put("phase", "aborted");
                p.put("reason", a.reason());
            }
        }
        return Map.entry("agent", p);
    }

    /** Transcript → UI items: user / assistant text, and tool calls merged with their results. */
    public static List<Map<String, Object>> historyItems(List<Map<String, Object>> messages) {
        List<Map<String, Object>> items = new ArrayList<>();
        Map<String, Map<String, Object>> calls = new LinkedHashMap<>();
        for (Map<String, Object> m : messages) {
            Object role = m.get("role");
            if ("user".equals(role)) {
                items.add(new LinkedHashMap<>(Map.of("role", "user", "text", String.valueOf(m.getOrDefault("content", "")))));
            } else if ("assistant".equals(role)) {
                Object c = m.get("content");
                if (c != null && !String.valueOf(c).isEmpty()) {
                    items.add(new LinkedHashMap<>(Map.of("role", "assistant", "text", String.valueOf(c))));
                }
                if (m.get("tool_calls") instanceof List<?> tcs) {
                    for (Object o : tcs) {
                        if (!(o instanceof Map<?, ?> tc)) {
                            continue;
                        }
                        Map<?, ?> fn = tc.get("function") instanceof Map<?, ?> f ? f : Map.of();
                        String args = String.valueOf(fn.get("arguments") == null ? "" : fn.get("arguments"));
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("role", "tool");
                        item.put("callId", String.valueOf(tc.get("id") == null ? "" : tc.get("id")));
                        item.put("name", String.valueOf(fn.get("name") == null ? "" : fn.get("name")));
                        item.put("args", args.substring(0, Math.min(200, args.length())));
                        item.put("ok", null);
                        item.put("preview", "");
                        calls.put((String) item.get("callId"), item);
                        items.add(item);
                    }
                }
            } else if ("tool".equals(role)) {
                Map<String, Object> item = calls.get(String.valueOf(m.getOrDefault("tool_call_id", "")));
                if (item != null) {
                    String content = String.valueOf(m.getOrDefault("content", ""));
                    item.put("preview", content.substring(0, Math.min(300, content.length())));
                    item.put("ok", !(content.startsWith("error") || content.startsWith("denied")
                            || content.startsWith("blocked") || content.startsWith("aborted")));
                }
            }
        }
        return items;
    }
}
