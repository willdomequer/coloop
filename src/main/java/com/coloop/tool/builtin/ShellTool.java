package com.coloop.tool.builtin;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import com.coloop.tool.core.Capability;
import com.coloop.tool.core.Param;
import com.coloop.tool.core.Tool;
import com.coloop.tool.core.ToolContext;
import com.coloop.tool.core.ToolSpec;

import lombok.Data;

/** exec: run a shell command in the workspace; minimal environment, timeout kills the whole process tree. */
public final class ShellTool implements Tool<ShellTool.Args> {
    static final int MAX_OUTPUT = 20_000;
    private static final Set<String> KEEP_ENV = Set.of("PATH", "HOME", "USER", "SHELL", "LANG", "LC_ALL", "TERM", "TMPDIR", "PWD");

    @Data
    public static class Args {
        @Param(required = true)
        private String command;
        @com.fasterxml.jackson.annotation.JsonProperty("timeout_s")
        private double timeoutS = 60.0;
        @Param("working directory relative to the workspace")
        private String cwd;
    }

    public ToolSpec spec() {
        return ToolSpec.builder().name("exec").argsType(Args.class).capability(Capability.EXEC).timeoutS(120.0)
                .description("Run a shell command in the workspace and return exit code + combined output.").build();
    }

    public String call(ToolContext ctx, Args a) throws Exception {
        Path ws = Workspace.real(ctx.workspaceOrCwd());
        Path cwd = ws;
        if (a.getCwd() != null && !a.getCwd().isBlank()) {
            Path cand = Workspace.real(ws.resolve(a.getCwd()));
            if (!cand.startsWith(ws)) {
                return "error: cwd outside workspace: " + a.getCwd();
            }
            cwd = cand;
        }
        ProcessBuilder pb = new ProcessBuilder(List.of("/bin/sh", "-c", a.getCommand())).directory(cwd.toFile())
                .redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        env.keySet().removeIf(k -> !KEEP_ENV.contains(k)); // no API keys / secrets for the command
        env.putIfAbsent("PATH", "/usr/local/bin:/usr/bin:/bin:/opt/homebrew/bin");
        Process proc;
        try {
            proc = pb.start();
        } catch (java.io.IOException e) {
            return "error: cannot start command: " + e.getMessage();
        }
        proc.getOutputStream().close();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Thread reader = Thread.ofVirtual().start(() -> {
            try (InputStream in = proc.getInputStream()) {
                in.transferTo(out);
            } catch (java.io.IOException ignored) {
                // process killed
            }
        });
        try {
            if (!proc.waitFor((long) (a.getTimeoutS() * 1000), TimeUnit.MILLISECONDS)) {
                kill(proc);
                return "error: timeout after " + fmt(a.getTimeoutS()) + "s (process killed): " + a.getCommand();
            }
        } catch (InterruptedException e) { // user interrupt: don't leave the command running
            kill(proc);
            throw e;
        }
        reader.join(2000);
        String text = out.toString(StandardCharsets.UTF_8);
        if (text.length() > MAX_OUTPUT) {
            text = text.substring(0, MAX_OUTPUT) + "\n… [truncated]";
        }
        return "exit_code=" + proc.exitValue() + "\n" + text;
    }

    static void kill(Process proc) {
        proc.descendants().forEach(ProcessHandle::destroyForcibly);
        proc.destroyForcibly();
    }

    private static String fmt(double d) {
        return d == Math.floor(d) ? String.valueOf((long) d) : String.valueOf(d);
    }
}
