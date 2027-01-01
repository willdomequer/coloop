package com.coloop.agent.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.coloop.agent.model.Checkpoint;
import com.coloop.agent.model.Tokens;
import com.coloop.common.Json;
import com.coloop.llm.model.ChatRequest;
import com.coloop.llm.model.LlmEvent;
import com.coloop.llm.model.LlmStream;

/**
 * 检查点压缩：较早的轮次由模型生成摘要；原始对话记录从不改动。切分点总是落在 user 消息上，
 * 因此 assistant 的 tool_calls 消息永远不会与其结果分离。
 */
public class CompactionService {
    static final String SUMMARY_SYSTEM = """
            You compress a conversation between a user and an AI agent into a checkpoint summary.
            The summary replaces the earlier turns, so it must preserve everything needed to continue the work.
            Write in the same language the user writes in. Use exactly these sections (omit a section only if empty):

            ## 目标 (Goal)
            ## 已完成 (Done)
            ## 关键决定 (Key decisions)
            ## 文件与符号 (Files & symbols) — paths, functions, commands, exact values, names, numbers
            ## 待办 (Open tasks)
            ## 用户偏好 (User preferences)

            Be specific: keep concrete facts (names, numbers, paths, answers given) verbatim. No preamble.""";
    static final int TOOL_RESULT_CHARS = 1500;
    static final int MAX_TRANSCRIPT_CHARS = 120_000;

    private final int protectLastN;

    public CompactionService(int protectLastN) {
        this.protectLastN = protectLastN;
    }

    /** (start, len - keep] 区间内最大的 user 消息下标；keep ≤ 未覆盖消息数的一半。 */
    static Integer findCut(List<Map<String, Object>> history, int start, int protect) {
        int n = history.size();
        int uncovered = n - start;
        if (uncovered < 2) {
            return null;
        }
        int keep = Math.max(1, Math.min(protect, uncovered / 2));
        for (int i = n - keep; i > start; i--) {
            if ("user".equals(history.get(i).get("role"))) {
                return i;
            }
        }
        return null;
    }

    static String renderTranscript(List<Map<String, Object>> messages) {
        List<String> lines = new ArrayList<>();
        for (Map<String, Object> m : messages) {
            String role = String.valueOf(m.getOrDefault("role", "?"));
            Object c = m.get("content");
            String content = c instanceof String s ? s : "";
            if ("tool".equals(role)) {
                if (content.length() > TOOL_RESULT_CHARS) {
                    content = content.substring(0, TOOL_RESULT_CHARS) + " …[truncated]";
                }
                lines.add("[tool result] " + content);
                continue;
            }
            if (!content.isEmpty()) {
                lines.add("[" + role + "] " + content);
            }
            if (m.get("tool_calls") instanceof List<?> calls) {
                for (Object o : calls) {
                    if (o instanceof Map<?, ?> tc && tc.get("function") instanceof Map<?, ?> fn) {
                        Object args = fn.get("arguments");
                        String a = args instanceof String s ? s : Json.write(args);
                        lines.add("[" + role + " → tool " + fn.get("name") + "] " + a.substring(0, Math.min(500, a.length())));
                    }
                }
            }
        }
        String text = String.join("\n", lines);
        return text.length() > MAX_TRANSCRIPT_CHARS
                ? "…[earlier part truncated]\n" + text.substring(text.length() - MAX_TRANSCRIPT_CHARS) : text;
    }

    /** 目标摘要大小：约为窗口的 1/8，介于 200 到 2000 token 之间。 */
    static int summaryBudget(Integer window) {
        return window == null || window == 0 ? 2000 : Math.max(200, Math.min(2000, window / 8));
    }

    public Checkpoint compact(LlmStream router, String model, List<Map<String, Object>> history, Checkpoint previous,
                              String guidance, Integer protect, Integer window) {
        int start = previous != null ? previous.covered() : 0;
        Integer cut = findCut(history, start, protect != null ? protect : protectLastN);
        if (cut == null) {
            return null;
        }
        int before = Tokens.estimateMessages(history.subList(start, history.size()))
                + (previous != null ? Tokens.estimateMessage(Map.of("content", previous.summary())) : 0);
        List<String> parts = new ArrayList<>();
        if (previous != null && !previous.summary().isEmpty()) {
            parts.add("Previous checkpoint summary (merge it into the new one):\n" + previous.summary());
        }
        parts.add("Conversation turns to compress:\n" + renderTranscript(history.subList(start, cut)));
        int budget = summaryBudget(window);
        parts.add("Length limit: the whole summary must stay under about " + budget + " tokens (≈" + budget
                + " 汉字 or " + budget * 3 / 4 + " English words). Prefer terse bullet points; keep exact facts.");
        if (guidance != null && !guidance.isBlank()) {
            parts.add("Extra instruction from the user for this summary: " + guidance);
        }
        // 不设输出上限：推理模型会把一部分额度花在思考上；长度由 prompt 控制
        ChatRequest req = ChatRequest.builder().model(model).messages(List.of(
                Map.of("role", "system", "content", SUMMARY_SYSTEM),
                Map.of("role", "user", "content", String.join("\n\n", parts)))).build();
        StringBuilder sb = new StringBuilder();
        router.stream(req, ev -> {
            if (ev instanceof LlmEvent.TextDelta t) {
                sb.append(t.text());
            }
        });
        String summary = sb.toString().strip();
        if (summary.isEmpty()) {
            return null;
        }
        int after = Tokens.estimateMessage(Map.of("content", summary))
                + Tokens.estimateMessages(history.subList(cut, history.size()));
        if (after >= before) { // 不能缩小上下文的摘要毫无用处
            return null;
        }
        return new Checkpoint(cut, summary, before, after);
    }
}
