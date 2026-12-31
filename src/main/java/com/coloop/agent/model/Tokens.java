package com.coloop.agent.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.coloop.common.Json;

/** Rough token estimation, model windows, and oldest-first trimming. */
public final class Tokens {
    public static final int DEFAULT_WINDOW = 32_000;
    private static final Map<String, Integer> WINDOWS = new LinkedHashMap<>();

    static {
        WINDOWS.put("hy4", 1_048_576);
        WINDOWS.put("gpt-4o", 128_000);
        WINDOWS.put("gpt-4.1", 1_000_000);
        WINDOWS.put("o3", 200_000);
        WINDOWS.put("o4-mini", 200_000);
        WINDOWS.put("claude-sonnet", 200_000);
        WINDOWS.put("claude-opus", 200_000);
        WINDOWS.put("claude-haiku", 200_000);
        WINDOWS.put("deepseek", 64_000);
        WINDOWS.put("qwen", 32_000);
        WINDOWS.put("llama", 8_000);
        WINDOWS.put("mistral", 32_000);
    }

    private Tokens() {
    }

    static boolean wide(int cp) {
        return (cp >= 0x2E80 && cp <= 0x9FFF) || (cp >= 0xAC00 && cp <= 0xD7AF) || (cp >= 0xF900 && cp <= 0xFAFF)
                || (cp >= 0xFF00 && cp <= 0xFFEF);
    }

    /** ~1 token per CJK char, ~3.5 chars per token otherwise; calibrated against real usage by the loop. */
    public static int estimate(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        long wide = text.codePoints().filter(Tokens::wide).count();
        long other = text.codePointCount(0, text.length()) - wide;
        return (int) Math.max(1, wide + (other + 2) * 2 / 7);
    }

    public static int estimateMessage(Map<String, Object> msg) {
        Object content = msg.get("content");
        int total = 0;
        if (content instanceof String s) {
            total = estimate(s);
        } else if (content instanceof List<?> parts) {
            for (Object p : parts) {
                total += estimate(Json.write(p));
            }
        }
        if (msg.get("tool_calls") instanceof List<?> calls) {
            for (Object c : calls) {
                total += estimate(Json.write(c));
            }
        }
        return total + 4;
    }

    public static int estimateMessages(List<Map<String, Object>> messages) {
        return messages.stream().mapToInt(Tokens::estimateMessage).sum();
    }

    public static int window(String model) {
        String name = model.toLowerCase();
        for (var e : WINDOWS.entrySet()) {
            if (name.contains(e.getKey())) {
                return e.getValue();
            }
        }
        return DEFAULT_WINDOW;
    }

    /** Drop the oldest non-system messages until the estimate fits; never leaves an orphan tool result first. */
    public static List<Map<String, Object>> fit(List<Map<String, Object>> messages, int window, int reserve) {
        int budget = Math.max(256, window - reserve);
        if (estimateMessages(messages) <= budget) {
            return new ArrayList<>(messages);
        }
        List<Map<String, Object>> head = messages.stream().filter(m -> "system".equals(m.get("role"))).toList();
        List<Map<String, Object>> rest = new ArrayList<>(messages.stream()
                .filter(m -> !"system".equals(m.get("role"))).toList());
        int headTokens = estimateMessages(head);
        while (rest.size() > 1 && headTokens + estimateMessages(rest) > budget) {
            rest.removeFirst();
            while (rest.size() > 1 && "tool".equals(rest.getFirst().get("role"))) {
                rest.removeFirst();
            }
        }
        List<Map<String, Object>> out = new ArrayList<>(head);
        out.addAll(rest);
        return out;
    }
}
