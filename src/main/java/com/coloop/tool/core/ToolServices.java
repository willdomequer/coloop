package com.coloop.tool.core;

import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

import lombok.Builder;
import lombok.Getter;
import lombok.Singular;

/**
 * What a tool batch may use: domain services looked up by type (memory, skills, sessions, cron, sub-agents …),
 * plus per-batch facts. Keeps the tool framework independent of the domains that contribute tools.
 */
@Getter
@Builder(toBuilder = true)
public class ToolServices {
    @Singular("service")
    private final Map<Class<?>, Object> services;
    /** a network tool ran in this run (or batch): memory/skill/cron writes are untrusted */
    private final boolean untrusted;
    /** sub-agent nesting depth of the run using these services */
    private final int depth;
    private final List<String> toolNames;
    /** forwards a child run's event to the parent run: (event, meta) */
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
