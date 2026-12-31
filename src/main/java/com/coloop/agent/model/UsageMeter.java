package com.coloop.agent.model;

import java.util.LinkedHashMap;
import java.util.Map;

import lombok.Data;

/** Process-wide accounting: API time, tokens per model, code changes (shown in the CLI exit summary). */
@Data
public class UsageMeter {
    private double apiSeconds;
    private final Map<String, ModelUsage> byModel = new LinkedHashMap<>();
    private long linesAdded;
    private long linesRemoved;

    @Data
    public static class ModelUsage {
        private long inputTokens;
        private long outputTokens;
        private long cacheReadTokens;
        private long cacheWriteTokens;
        private long requests;
    }

    public synchronized ModelUsage model(String spec) {
        return byModel.computeIfAbsent(spec, k -> new ModelUsage());
    }

    public synchronized void addApiSeconds(double s) {
        apiSeconds += s;
    }

    public synchronized void addCodeChanges(long added, long removed) {
        linesAdded += added;
        linesRemoved += removed;
    }
}
