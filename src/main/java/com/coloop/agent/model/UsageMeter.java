package com.coloop.agent.model;

import java.util.LinkedHashMap;
import java.util.Map;

import lombok.Data;

/** 进程级统计：API 耗时、各模型 token 用量、代码改动（显示在 CLI 退出摘要中）。 */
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
