package com.coloop.llm.provider;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.coloop.common.Json;
import com.coloop.common.RetryableException;

import tools.jackson.databind.JsonNode;

/** Ollama: chat through its OpenAI-compatible /v1 endpoint, model discovery through /api/tags. */
public class OllamaProvider extends OpenAiCompatProvider {
    public OllamaProvider(String baseUrl) {
        super(null, baseUrl.replaceAll("/+$", "").endsWith("/v1") ? baseUrl : baseUrl.replaceAll("/+$", "") + "/v1",
                Duration.ofSeconds(300), false);
    }

    String nativeRoot() {
        return getBaseUrl().substring(0, getBaseUrl().length() - "/v1".length());
    }

    @Override
    public List<Map<String, Object>> listModels(int timeoutSeconds) {
        try {
            HttpResponse<String> resp = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create(nativeRoot() + "/api/tags"))
                            .timeout(Duration.ofSeconds(timeoutSeconds)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 400) {
                return super.listModels(timeoutSeconds);
            }
            List<Map<String, Object>> out = new ArrayList<>();
            for (JsonNode m : Json.tree(resp.body()).path("models")) {
                JsonNode d = m.path("details");
                String desc = (d.path("parameter_size").asString("") + " " + d.path("quantization_level").asString("")).strip();
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", m.path("name").asString(m.path("model").asString("")));
                row.put("description", desc);
                out.add(row);
            }
            return out;
        } catch (IOException e) {
            throw new RetryableException("cannot reach Ollama at " + nativeRoot() + ": " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return List.of();
        }
    }
}
