package com.coloop.tool.core;

import java.nio.file.Path;

import lombok.Builder;
import lombok.Getter;

/** Per-batch context handed to tools: identity, workspace, frozen permission mode, abort, and services. */
@Getter
@Builder(toBuilder = true)
public class ToolContext {
    private final String runId;
    private final String sessionId;
    @Builder.Default
    private final String agentId = "main";
    private final Path workspace;
    @Builder.Default
    private final String permissionMode = "auto";
    private final AbortSignal abort;
    private final ToolServices services;

    public Path workspaceOrCwd() {
        return (workspace != null ? workspace : Path.of("")).toAbsolutePath().normalize();
    }

    public ToolServices services() {
        return services != null ? services : ToolServices.builder().build();
    }
}
