package com.coloop.tool.core;

import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

import lombok.Builder;
import lombok.Getter;
import lombok.Singular;

/**
 * 一批工具可使用的内容：按类型查找的领域服务（memory、skills、sessions、cron、sub-agents …），
 * 以及每批次的状态信息。使工具框架独立于提供工具的各个领域。
 */
@Getter
@Builder(toBuilder = true)
public class ToolServices {
    @Singular("service")
    private final Map<Class<?>, Object> services;
    /** 本次运行（或批次）中执行过网络工具：memory/skill/cron 的写入不可信 */
    private final boolean untrusted;
    /** 使用这些服务的运行所处的子 agent 嵌套深度 */
    private final int depth;
    private final List<String> toolNames;
    /** 将子运行的事件转发给父运行：(event, meta) */
    private final BiConsumer<Object, Map<String, Object>> emit;

    public <T> T get(Class<T> type) {
        Object s = services == null ? null : services.get(type);
        return type.isInstance(s) ? type.cast(s) : null;
    }

    public <T> T require(Class<T> type, String what) {
        T s = get(type);
        if (s == null) {
            throw new IllegalStateException(what + " is not available");
        }
        return s;
    }
}
