package com.coloop.common;

import java.util.List;
import java.util.Map;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** One shared JSON mapper; transcript messages are plain {@code Map<String,Object>} (OpenAI chat format). */
public final class Json {
    public static final JsonMapper MAPPER = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
    };
    private static final TypeReference<List<Object>> LIST = new TypeReference<>() {
    };

    private Json() {
    }

    public static String write(Object value) {
        return MAPPER.writeValueAsString(value);
    }

    public static Map<String, Object> readMap(String text) {
        return MAPPER.readValue(text, MAP);
    }

    public static List<Object> readList(String text) {
        return MAPPER.readValue(text, LIST);
    }

    public static JsonNode tree(String text) {
        return MAPPER.readTree(text);
    }

    public static <T> T convert(Object value, Class<T> type) {
        return MAPPER.convertValue(value, type);
    }

    /** Parse tool-call arguments; malformed JSON is kept as {@code {"__raw__": text}} like the Python edition. */
    public static Map<String, Object> parseArguments(String raw) {
        if (raw == null || raw.isBlank()) {
            return new java.util.LinkedHashMap<>();
        }
        try {
            Object v = MAPPER.readValue(raw, Object.class);
            if (v instanceof Map<?, ?> m) {
                @SuppressWarnings("unchecked")
                Map<String, Object> typed = (Map<String, Object>) m;
                return new java.util.LinkedHashMap<>(typed);
            }
            return new java.util.LinkedHashMap<>(Map.of("__value__", v));
        } catch (RuntimeException e) {
            return new java.util.LinkedHashMap<>(Map.of("__raw__", raw));
        }
    }
}
