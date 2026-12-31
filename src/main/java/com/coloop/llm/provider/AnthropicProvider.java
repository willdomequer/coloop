package com.coloop.llm.provider;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import com.coloop.common.AbortedException;
import com.coloop.common.ContextOverflowException;
import com.coloop.common.Json;
import com.coloop.common.RetryableException;
import com.coloop.llm.model.ChatRequest;
import com.coloop.llm.model.LlmEvent;

import tools.jackson.databind.JsonNode;

/**
 * Anthropic Messages API ({@code POST /v1/messages}, streaming). Internal OpenAI-format messages are converted:
 * system → top-level {@code system} with a cache breakpoint, assistant tool_calls → tool_use blocks, tool
 * messages → tool_result blocks in a user turn.
 */
public class AnthropicProvider implements Provider {
    static final String API_VERSION = "2023-06-01";
    static final int DEFAULT_MAX_TOKENS = 8192;
    private static final Map<String, String> STOP = Map.of("end_turn", "stop", "tool_use", "tool_calls",
            "max_tokens", "length", "stop_sequence", "stop");

    private final String apiKey;
    private final String baseUrl;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();

    public AnthropicProvider(String apiKey, String baseUrl) {
        this.apiKey = apiKey;
        String b = baseUrl.replaceAll("/+$", "");
        this.baseUrl = b.endsWith("/v1") ? b.substring(0, b.length() - 3) : b;
    }

    static String textOf(Object content) {
        if (content instanceof String s) {
            return s;
        }
        if (content instanceof List<?> list) {
            StringBuilder sb = new StringBuilder();
            for (Object o : list) {
                if (o instanceof Map<?, ?> m && m.get("text") != null) {
                    sb.append(m.get("text"));
                }
            }
            return sb.toString();
        }
        return "";
    }

    /** OpenAI-format messages → (system text, strictly alternating Anthropic messages). */
    static Map.Entry<String, List<Map<String, Object>>> convertMessages(List<Map<String, Object>> messages) {
        List<String> system = new ArrayList<>();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> m : messages) {
            String role = String.valueOf(m.get("role"));
            switch (role) {
                case "system" -> {
                    String t = textOf(m.get("content"));
                    if (!t.isEmpty()) {
                        system.add(t);
                    }
                }
                case "user" -> push(out, "user", List.of(textBlock(orEmpty(textOf(m.get("content"))))));
                case "assistant" -> {
                    List<Map<String, Object>> blocks = new ArrayList<>();
                    String t = textOf(m.get("content"));
                    if (!t.isEmpty()) {
                        blocks.add(textBlock(t));
                    }
                    if (m.get("tool_calls") instanceof List<?> calls) {
                        for (Object c : calls) {
                            Map<?, ?> tc = (Map<?, ?>) c;
                            Map<?, ?> fn = tc.get("function") instanceof Map<?, ?> f ? f : Map.of();
                            Object args = fn.get("arguments");
                            Map<String, Object> input = args instanceof String s ? Json.parseArguments(s)
                                    : args instanceof Map<?, ?> am ? castMap(am) : new HashMap<>();
                            Map<String, Object> b = new LinkedHashMap<>();
                            b.put("type", "tool_use");
                            b.put("id", String.valueOf(tc.get("id") == null ? "" : tc.get("id")));
                            b.put("name", String.valueOf(fn.get("name") == null ? "" : fn.get("name")));
                            b.put("input", input);
                            blocks.add(b);
                        }
                    }
                    push(out, "assistant", blocks.isEmpty() ? List.of(textBlock("(empty)")) : blocks);
                }
                case "tool" -> {
                    Map<String, Object> b = new LinkedHashMap<>();
                    b.put("type", "tool_result");
                    b.put("tool_use_id", String.valueOf(m.getOrDefault("tool_call_id", "")));
                    String c = textOf(m.get("content"));
                    b.put("content", c.isEmpty() ? "(no output)" : c);
                    push(out, "user", List.of(b));
                }
                default -> {
                }
            }
        }
        if (!out.isEmpty() && !"user".equals(out.getFirst().get("role"))) {
            out.addFirst(new LinkedHashMap<>(Map.of("role", "user", "content",
                    new ArrayList<>(List.of(textBlock("(continue)"))))));
        }
        return Map.entry(String.join("\n\n", system), out);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Map<?, ?> m) {
        return new LinkedHashMap<>((Map<String, Object>) m);
    }

    private static String orEmpty(String s) {
        return s.isEmpty() ? "(empty)" : s;
    }

    private static Map<String, Object> textBlock(String text) {
        return new LinkedHashMap<>(Map.of("type", "text", "text", text));
    }

    @SuppressWarnings("unchecked")
    private static void push(List<Map<String, Object>> out, String role, List<Map<String, Object>> blocks) {
        if (blocks.isEmpty()) {
            return;
        }
        if (!out.isEmpty() && role.equals(out.getLast().get("role"))) {
            ((List<Object>) out.getLast().get("content")).addAll(blocks);
        } else {
            Map<String, Object> turn = new LinkedHashMap<>();
            turn.put("role", role);
            turn.put("content", new ArrayList<>(blocks));
            out.add(turn);
        }
    }

    static List<Map<String, Object>> convertTools(List<Map<String, Object>> tools) {
        if (tools == null || tools.isEmpty()) {
            return null;
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> t : tools) {
            @SuppressWarnings("unchecked")
            Map<String, Object> fn = t.get("function") instanceof Map<?, ?> f ? (Map<String, Object>) f : t;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", fn.get("name"));
            row.put("description", fn.getOrDefault("description", ""));
            row.put("input_schema", fn.getOrDefault("parameters", Map.of("type", "object", "properties", Map.of())));
            out.add(row);
        }
        return out;
    }

    Map<String, Object> body(ChatRequest req) {
        List<Map<String, Object>> msgs = new ArrayList<>();
        if (req.getSystem() != null) {
            msgs.add(Map.of("role", "system", "content", req.getSystem()));
        }
        msgs.addAll(req.getMessages());
        var converted = convertMessages(msgs);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", req.getModel());
        body.put("messages", converted.getValue());
        body.put("max_tokens", req.getMaxTokens() != null ? req.getMaxTokens() : DEFAULT_MAX_TOKENS);
        body.put("stream", true);
        if (!converted.getKey().isEmpty()) {
            body.put("system", List.of(Map.of("type", "text", "text", converted.getKey(),
                    "cache_control", Map.of("type", "ephemeral"))));
        }
        var tools = convertTools(req.getTools());
        if (tools != null) {
            body.put("tools", tools);
            body.put("tool_choice", Map.of("type", switch (req.getToolChoice()) {
                case "required" -> "any";
                case "none" -> "none";
                default -> "auto";
            }));
        }
        if (req.getTemperature() != null) {
            body.put("temperature", req.getTemperature());
        }
        return body;
    }

    private HttpRequest.Builder request(String path) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("content-type", "application/json").header("anthropic-version", API_VERSION);
        if (apiKey != null) {
            b.header("x-api-key", apiKey);
        }
        return b;
    }

    @Override
    public void stream(ChatRequest req, Consumer<LlmEvent> sink) {
        HttpResponse<InputStream> resp;
        try {
            resp = http.send(request("/v1/messages").timeout(Duration.ofSeconds(120))
                    .POST(HttpRequest.BodyPublishers.ofString(Json.write(body(req)))).build(),
                    HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AbortedException();
        } catch (IOException e) {
            throw new RetryableException("provider connection error: " + e);
        }
        Map<Integer, String[]> blocks = new HashMap<>(); // index -> {type, id, name, json}
        String stop = "stop";
        int input = 0, cacheRead = 0, cacheWrite = 0;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
            if (resp.statusCode() >= 400) {
                throw HttpErrors.of(resp.statusCode(), r.lines().reduce("", String::concat));
            }
            String line;
            while ((line = r.readLine()) != null) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new AbortedException();
                }
                if (!line.startsWith("data:") || line.substring(5).isBlank()) {
                    continue;
                }
                JsonNode ev;
                try {
                    ev = Json.tree(line.substring(5).strip());
                } catch (RuntimeException e) {
                    continue;
                }
                int idx = ev.path("index").asInt(0);
                switch (ev.path("type").asString("")) {
                    case "message_start" -> {
                        JsonNode u = ev.path("message").path("usage");
                        cacheRead = u.path("cache_read_input_tokens").asInt(0);
                        cacheWrite = u.path("cache_creation_input_tokens").asInt(0);
                        input = u.path("input_tokens").asInt(0) + cacheRead + cacheWrite;
                    }
                    case "content_block_start" -> {
                        JsonNode cb = ev.path("content_block");
                        blocks.put(idx, new String[]{cb.path("type").asString(""), cb.path("id").asString(""),
                                cb.path("name").asString(""), ""});
                    }
                    case "content_block_delta" -> {
                        JsonNode d = ev.path("delta");
                        switch (d.path("type").asString("")) {
                            case "text_delta" -> sink.accept(new LlmEvent.TextDelta(d.path("text").asString("")));
                            case "thinking_delta" -> sink.accept(new LlmEvent.ReasoningDelta(d.path("thinking").asString("")));
                            case "input_json_delta" -> blocks.computeIfAbsent(idx,
                                    k -> new String[]{"tool_use", "", "", ""})[3] += d.path("partial_json").asString("");
                            default -> {
                            }
                        }
                    }
                    case "content_block_stop" -> {
                        String[] b = blocks.remove(idx);
                        if (b != null && "tool_use".equals(b[0])) {
                            sink.accept(new LlmEvent.ToolCall(b[1], b[2], Json.parseArguments(b[3])));
                        }
                    }
                    case "message_delta" -> {
                        String reason = ev.path("delta").path("stop_reason").asString(null);
                        if (reason != null) {
                            stop = STOP.getOrDefault(reason, reason);
                        }
                        sink.accept(new LlmEvent.Usage(input, ev.path("usage").path("output_tokens").asInt(0),
                                cacheRead, cacheWrite));
                        input = cacheRead = cacheWrite = 0;
                    }
                    case "error" -> {
                        JsonNode err = ev.path("error");
                        String msg = err.path("type").asString("error") + ": " + err.path("message").asString("");
                        if (msg.toLowerCase().contains("prompt is too long")) {
                            throw new ContextOverflowException(msg);
                        }
                        throw new RetryableException(msg, "overloaded_error".equals(err.path("type").asString()) ? 529 : null);
                    }
                    default -> {
                    }
                }
            }
        } catch (IOException e) {
            throw new RetryableException("provider connection error: " + e);
        }
        sink.accept(new LlmEvent.StreamEnd(stop));
    }

    @Override
    public List<Map<String, Object>> listModels(int timeoutSeconds) {
        try {
            HttpResponse<String> resp = http.send(request("/v1/models").timeout(Duration.ofSeconds(timeoutSeconds))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 400) {
                throw HttpErrors.of(resp.statusCode(), resp.body());
            }
            List<Map<String, Object>> out = new ArrayList<>();
            for (JsonNode i : Json.tree(resp.body()).path("data")) {
                out.add(Map.of("id", i.path("id").asString(""), "description", i.path("display_name").asString("")));
            }
            return out;
        } catch (IOException e) {
            throw new RetryableException("provider connection error: " + e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return List.of();
        }
    }
}
