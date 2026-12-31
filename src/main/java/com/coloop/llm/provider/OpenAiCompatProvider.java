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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import com.coloop.common.AbortedException;
import com.coloop.common.Json;
import com.coloop.common.RetryableException;
import com.coloop.llm.model.ChatRequest;
import com.coloop.llm.model.LlmEvent;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * OpenAI-compatible {@code /chat/completions} provider (OpenAI, OpenRouter, DeepSeek, vLLM, Ollama /v1, 混元 …).
 * Streams SSE with the JDK HttpClient; for gateways whose TLS stack the JDK rejects, falls back to {@code curl}.
 */
@Slf4j
public class OpenAiCompatProvider implements Provider {
    private static final String STATUS_MARK = "__COLOOP_HTTP_STATUS__";
    private final String apiKey;
    @Getter
    private final String baseUrl;
    private final Duration timeout;
    private final boolean curlFallback;
    private final HttpClient http;

    public OpenAiCompatProvider(String apiKey, String baseUrl) {
        this(apiKey, baseUrl, Duration.ofSeconds(120), true);
    }

    public OpenAiCompatProvider(String apiKey, String baseUrl, Duration timeout, boolean curlFallback) {
        this.apiKey = apiKey;
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.timeout = timeout;
        this.curlFallback = curlFallback;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15))
                .version(HttpClient.Version.HTTP_1_1).build();
    }

    /** Accepts a base URL ({@code …/v1}) or a full {@code …/chat/completions} URL. */
    static String endpoint(String base) {
        return base.endsWith("/chat/completions") ? base : base + "/chat/completions";
    }

    String modelsUrl() {
        String b = baseUrl.endsWith("/chat/completions")
                ? baseUrl.substring(0, baseUrl.length() - "/chat/completions".length()) : baseUrl;
        return b + "/models";
    }

    Map<String, Object> body(ChatRequest req) {
        List<Map<String, Object>> messages = new ArrayList<>();
        if (req.getSystem() != null) {
            messages.add(Map.of("role", "system", "content", req.getSystem()));
        }
        messages.addAll(req.getMessages());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", req.getModel());
        body.put("messages", messages);
        body.put("stream", true);
        body.put("stream_options", Map.of("include_usage", true));
        if (req.getTools() != null && !req.getTools().isEmpty()) {
            body.put("tools", req.getTools());
            body.put("tool_choice", req.getToolChoice());
        }
        if (req.getTemperature() != null) {
            body.put("temperature", req.getTemperature());
        }
        if (req.getMaxTokens() != null) {
            body.put("max_tokens", req.getMaxTokens());
        }
        return body;
    }

    private Map<String, String> headers(boolean stream) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("content-type", "application/json");
        h.put("accept", stream ? "text/event-stream" : "application/json");
        if (apiKey != null && !apiKey.isEmpty()) {
            h.put("authorization", "Bearer " + apiKey);
        }
        return h;
    }

    @Override
    public void stream(ChatRequest request, Consumer<LlmEvent> sink) {
        String payload = Json.write(body(request));
        String url = endpoint(baseUrl);
        try {
            streamHttp(url, payload, sink);
        } catch (RetryableException e) {
            if (curlFallback && isSslError(e)) {
                log.debug("JDK TLS failed ({}), retrying with curl", e.getMessage());
                streamCurl(url, payload, sink);
            } else {
                throw e;
            }
        }
    }

    static boolean isSslError(Throwable e) {
        String m = String.valueOf(e.getMessage()).toLowerCase();
        return m.contains("ssl") || m.contains("record layer") || m.contains("handshake") || m.contains("wrong version");
    }

    private void streamHttp(String url, String payload, Consumer<LlmEvent> sink) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(timeout)
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
        headers(true).forEach(b::header);
        HttpResponse<InputStream> resp;
        try {
            resp = http.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AbortedException();
        } catch (IOException e) {
            throw new RetryableException("provider connection error: " + e);
        }
        try (InputStream in = resp.body();
             BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            if (resp.statusCode() >= 400) {
                throw HttpErrors.of(resp.statusCode(), new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
            SseParser parser = new SseParser(sink);
            String line;
            while ((line = reader.readLine()) != null) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new AbortedException();
                }
                parser.feed(line);
            }
            parser.finish();
        } catch (IOException e) {
            if (Thread.currentThread().isInterrupted()) {
                throw new AbortedException();
            }
            throw new RetryableException("provider connection error: " + e);
        }
    }

    private void streamCurl(String url, String payload, Consumer<LlmEvent> sink) {
        List<String> cmd = new ArrayList<>(List.of("curl", "-sN", "--http1.1", "--max-time",
                String.valueOf(timeout.toSeconds()), "-X", "POST", url));
        headers(true).forEach((k, v) -> {
            cmd.add("-H");
            cmd.add(k + ": " + v);
        });
        cmd.addAll(List.of("--data-binary", "@-", "-w", "\n" + STATUS_MARK + "%{http_code}"));
        Process proc;
        try {
            proc = new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            try (var out = proc.getOutputStream()) {
                out.write(payload.getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            throw new RetryableException("provider connection error (curl): " + e.getMessage());
        }
        SseParser parser = new SseParser(sink);
        int status = 0;
        StringBuilder rawTail = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (Thread.currentThread().isInterrupted()) {
                    proc.destroyForcibly();
                    throw new AbortedException();
                }
                int idx = line.indexOf(STATUS_MARK);
                if (idx >= 0) {
                    parser.feed(line.substring(0, idx));
                    status = Integer.parseInt(line.substring(idx + STATUS_MARK.length()).strip());
                    continue;
                }
                if (!line.isBlank() && !line.startsWith("data:") && !line.startsWith(":") && !line.startsWith("{")) {
                    rawTail.append(line).append('\n');
                }
                parser.feed(line);
            }
            proc.waitFor();
        } catch (IOException | NumberFormatException e) {
            throw new RetryableException("provider connection error (curl): " + e.getMessage());
        } catch (InterruptedException e) {
            proc.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new AbortedException();
        }
        if (status == 0 && proc.exitValue() != 0 && !parser.hasToolCalls()) {
            throw new RetryableException("provider connection error (curl rc=" + proc.exitValue() + ")");
        }
        if (status >= 400) {
            throw HttpErrors.of(status, rawTail.isEmpty() ? "HTTP " + status : rawTail.toString());
        }
        parser.finish();
    }

    @Override
    public List<Map<String, Object>> listModels(int timeoutSeconds) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(modelsUrl()))
                .timeout(Duration.ofSeconds(timeoutSeconds)).GET();
        headers(false).forEach((k, v) -> {
            if (!"content-type".equals(k)) {
                b.header(k, v);
            }
        });
        String text;
        int status;
        try {
            HttpResponse<String> resp = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            status = resp.statusCode();
            text = resp.body();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AbortedException();
        } catch (IOException e) {
            if (!(curlFallback && isSslError(e))) {
                throw new RetryableException("provider connection error: " + e);
            }
            String[] r = curlGet(modelsUrl(), timeoutSeconds);
            status = Integer.parseInt(r[0]);
            text = r[1];
        }
        if (status >= 400) {
            throw HttpErrors.of(status, text);
        }
        Object data = Json.MAPPER.readValue(text, Object.class);
        Object items = data instanceof Map<?, ?> m ? m.get("data") : data;
        List<Map<String, Object>> out = new ArrayList<>();
        if (items instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> typed = (Map<String, Object>) m;
                    out.add(typed);
                }
            }
        }
        return out;
    }

    private String[] curlGet(String url, int timeoutSeconds) {
        List<String> cmd = new ArrayList<>(List.of("curl", "-s", "--http1.1", "--max-time",
                String.valueOf(Math.max(1, timeoutSeconds)), url));
        headers(false).forEach((k, v) -> {
            cmd.add("-H");
            cmd.add(k + ": " + v);
        });
        cmd.addAll(List.of("-w", "\n" + STATUS_MARK + "%{http_code}"));
        try {
            Process p = new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            p.waitFor();
            int idx = out.lastIndexOf(STATUS_MARK);
            if (idx < 0) {
                throw new RetryableException("provider connection error (curl rc=" + p.exitValue() + ")");
            }
            return new String[]{out.substring(idx + STATUS_MARK.length()).strip(), out.substring(0, idx).strip()};
        } catch (IOException e) {
            throw new RetryableException("provider connection error (curl): " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AbortedException();
        }
    }
}
