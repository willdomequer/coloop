package com.coloop.tool.builtin;

import java.nio.file.Path;

import com.coloop.tool.core.ToolContext;

/** 文件工具和 shell 工具共用的工作区路径检查。 */
public final class Workspace {
    private Workspace() {
    }

    /** 在工作区内解析 {@code rel}；若越出工作区（含符号链接）则返回 null。 */
    public static Path resolve(ToolContext ctx, String rel) {
        Path ws = real(ctx.workspaceOrCwd());
        Path candidate = real(ws.resolve(rel));
        return candidate.startsWith(ws) ? candidate : null;
    }

    static Path real(Path p) {
        Path abs = p.toAbsolutePath().normalize();
        Path existing = abs;
        while (existing != null && !existing.toFile().exists()) {
            existing = existing.getParent();
        }
        if (existing == null) {
            return abs;
        }
        try {
            return existing.toRealPath().resolve(existing.relativize(abs)).normalize();
        } catch (java.io.IOException e) {
            return abs;
        }
    }
}
