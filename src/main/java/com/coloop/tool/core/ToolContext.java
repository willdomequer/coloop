package com.coloop.tool.core;

import java.nio.file.Path;

import lombok.Builder;
import lombok.Getter;

/** 每批次传给工具的上下文：身份、工作区、冻结的权限模式、中止信号和服务。 */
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
