package com.coloop.agent.model;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;

import com.coloop.tool.builtin.AgentTools;

import lombok.Builder;
import lombok.Getter;
import lombok.Setter;

/** Per-session state carried across runs: history, checkpoint, snapshots, todos, steer inbox, totals. */
@Getter
@Setter
@Builder
public class RunContext implements AgentTools.TodoHolder {
    private String runId;
    private String sessionId;
    @Builder.Default
    private String agentId = "main";
    private Path workspace;
    @Builder.Default
    private String permissionMode = "auto";
    private Integer maxTurns;
    private String modelOverride;
    @Builder.Default
    private List<Map<String, Object>> history = new ArrayList<>();
    private Checkpoint checkpoint;
    @Builder.Default
    private Map<String, Long> totals = new LinkedHashMap<>(Map.of("runs", 0L, "turns", 0L, "input_tokens", 0L,
            "output_tokens", 0L, "compactions", 0L));
    private int lastInputTokens;
    /** frozen per session (prefix-cache friendly); refreshed after compaction */
    private String memorySnapshot;
    private String skillsSnapshot;
    /** history index → hidden recalled-memory suffix (sent to the model, never stored) */
    @Builder.Default
    private Map<Integer, String> recall = new HashMap<>();
    @Builder.Default
    private List<AgentTools.TodoItem> todos = new ArrayList<>();
    /** a network tool ran in the current run → memory writes are untrusted */
    private boolean networkUsed;
    /** provider-reported / estimated tokens, learned from usage */
    @Builder.Default
    private double tokenScale = 1.0;
    /** steer messages, injected before the next model call */
    @Builder.Default
    private ConcurrentLinkedQueue<String> inbox = new ConcurrentLinkedQueue<>();
    /** (prepend, append) from before_prompt_build hooks, per run */
    @Builder.Default
    private String[] pluginContext = {"", ""};

    public void addTotal(String key, long delta) {
        totals.merge(key, delta, Long::sum);
    }
}
