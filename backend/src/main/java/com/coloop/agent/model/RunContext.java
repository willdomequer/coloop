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

/** 跨多次运行保留的会话级状态：历史、检查点、快照、待办、steer 收件箱、累计统计。 */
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
    /** 每个会话内冻结（利于 prefix cache）；压缩后刷新 */
    private String memorySnapshot;
    private String skillsSnapshot;
    /** 历史下标 → 隐藏的召回记忆后缀（发送给模型，但从不存储） */
    @Builder.Default
    private Map<Integer, String> recall = new HashMap<>();
    @Builder.Default
    private List<AgentTools.TodoItem> todos = new ArrayList<>();
    /** 当前运行中执行过网络工具 → 记忆写入不可信 */
    private boolean networkUsed;
    /** provider 上报 token 数 / 估算 token 数，根据 usage 学习得到 */
    @Builder.Default
    private double tokenScale = 1.0;
    /** steer 消息，在下一次模型调用前注入 */
    @Builder.Default
    private ConcurrentLinkedQueue<String> inbox = new ConcurrentLinkedQueue<>();
    /** 来自 before_prompt_build hook 的 (prepend, append)，按运行区分 */
    @Builder.Default
    private String[] pluginContext = {"", ""};

    public void addTotal(String key, long delta) {
        totals.merge(key, delta, Long::sum);
    }
}
