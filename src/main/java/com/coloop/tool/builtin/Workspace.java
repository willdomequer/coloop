package com.coloop.tool.builtin;

import java.nio.file.Path;

import com.coloop.tool.core.ToolContext;

/** Workspace path checks shared by file and shell tools. */
public final class Workspace {
    private Workspace() {
    }

    /** Resolve {@code rel} inside the workspace; null when it escapes (symlinks included). */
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
