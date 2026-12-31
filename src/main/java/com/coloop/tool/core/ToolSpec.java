package com.coloop.tool.core;

import java.util.LinkedHashMap;
import java.util.Map;

import lombok.Builder;
import lombok.Getter;

/** 工具元数据。{@code argsType} 是一个普通类，其字段即参数（字段初始值作为默认值）。 */
@Getter
@Builder(toBuilder = true)
public class ToolSpec {
    private final String name;
    private final String description;
    private final Class<?> argsType;
    @Builder.Default
    private final Capability capability = Capability.READ;
    /** null → 自动推导：read/network 工具并行执行，write/exec 从不并行 */
    private final Boolean parallelSafe;
    @Builder.Default
    private final double timeoutS = 60.0;
    @Builder.Default
    private final int maxResultChars = 20_000;
    /** 需等待人工（clarify）：从不在并行批次中执行 */
    private final boolean interactive;

    public boolean isParallelSafe() {
        if (capability == Capability.WRITE || capability == Capability.EXEC) {
            return false;
        }
        return parallelSafe != null ? parallelSafe : (capability == Capability.READ || capability == Capability.NETWORK);
    }

    public Map<String, Object> jsonSchema() {
        Map<String, Object> fn = new LinkedHashMap<>();
        fn.put("name", name);
        fn.put("description", description);
        fn.put("parameters", Schemas.of(argsType));
        return Map.of("type", "function", "function", fn);
    }
}
