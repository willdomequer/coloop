package com.coloop.llm.provider;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;

import com.coloop.common.Json;
import com.coloop.llm.model.LlmEvent;

import tools.jackson.databind.JsonNode;

/** Incremental parser for OpenAI chat-completions SSE lines; accumulates streamed tool calls. */
final class SseParser {
    private final Consumer<LlmEvent> sink;
    private final Map<Integer, String[]> tools = new TreeMap<>(); // index -> {id, name, arguments}
    private String finish;

    SseParser(Consumer<LlmEvent> sink) {
        this.sink = sink;
    }

    void feed(String rawLine) {
        String line = rawLine.strip();
        if (line.isEmpty() || line.startsWith(":")) {
            return;
        }
        String data = line.startsWith("data:") ? line.substring(5).strip() : line;
        if ("[DONE]".equals(data) || !data.startsWith("{")) {
            return;
        }
        JsonNode chunk;
        try {
            chunk = Json.tree(data);
        } catch (RuntimeException e) {
            return;
        }
        JsonNode usage = chunk.get("usage");
        if (usage != null && usage.isObject()) {
            sink.accept(new LlmEvent.Usage(usage.path("prompt_tokens").asInt(0),
                    usage.path("completion_tokens").asInt(0),
                    usage.path("prompt_tokens_details").path("cached_tokens").asInt(0), 0));
        }
        for (JsonNode choice : chunk.path("choices")) {
            JsonNode delta = choice.path("delta");
            String fr = choice.path("finish_reason").asString(null);
            if (fr != null && !fr.isEmpty()) {
                finish = fr;
            }
            String content = delta.path("content").asString(null);
            if (content != null && !content.isEmpty()) {
                sink.accept(new LlmEvent.TextDelta(content));
            }
            String reasoning = delta.path("reasoning_content").asString(null);
            if (reasoning == null || reasoning.isEmpty()) {
                reasoning = delta.path("reasoning").asString(null);
            }
            if (reasoning != null && !reasoning.isEmpty()) {
                sink.accept(new LlmEvent.ReasoningDelta(reasoning));
            }
            for (JsonNode tc : delta.path("tool_calls")) {
                String[] slot = tools.computeIfAbsent(tc.path("index").asInt(0), k -> new String[]{null, "", ""});
                if (tc.hasNonNull("id") && !tc.get("id").asString().isEmpty()) {
                    slot[0] = tc.get("id").asString();
                }
                JsonNode fn = tc.path("function");
                slot[1] += fn.path("name").asString("");
                slot[2] += fn.path("arguments").asString("");
            }
        }
    }

    void finish() {
        List<LlmEvent> out = new ArrayList<>();
        tools.forEach((idx, slot) -> {
            if (!slot[1].isEmpty()) {
                out.add(new LlmEvent.ToolCall(slot[0] != null ? slot[0] : "call_" + idx, slot[1],
                        Json.parseArguments(slot[2])));
            }
        });
        out.forEach(sink);
        sink.accept(new LlmEvent.StreamEnd(finish != null ? finish : "stop"));
    }

    boolean hasToolCalls() {
        return !tools.isEmpty();
    }
}
