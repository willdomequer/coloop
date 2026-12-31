package com.coloop.tool.core;

import java.util.LinkedHashMap;
import java.util.Map;

import lombok.Builder;
import lombok.Getter;
import lombok.Setter;

/** Tool metadata. {@code argsType} is a plain class whose fields (with initializers as defaults) are the arguments. */
@Getter
@Builder(toBuilder = true)
public class ToolSpec {
    private final String name;
    private final String description;
    private final Class<?> argsType;
    @Setter
    @Builder.Default
    private Capability capability = Capability.READ;
    /** null → derived: read/network tools run in parallel, write/exec never */
    private final Boolean parallelSafe;
    @Builder.Default
    private final double timeoutS = 60.0;
    @Builder.Default
    private final int maxResultChars = 20_000;
    /** waits on a human (clarify): never run in a parallel batch */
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
