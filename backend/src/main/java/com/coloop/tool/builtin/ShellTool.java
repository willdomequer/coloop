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

/** exec：在工作区中执行 shell 命令；最小化环境变量，超时则杀掉整个进程树。 */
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
        env.keySet().removeIf(k -> !KEEP_ENV.contains(k)); // 不向命令暴露 API key / 密钥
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
                // 进程已被杀掉
            }
        });
        try {
            if (!proc.waitFor((long) (a.getTimeoutS() * 1000), TimeUnit.MILLISECONDS)) {
                kill(proc);
                return "error: timeout after " + fmt(a.getTimeoutS()) + "s (process killed): " + a.getCommand();
            }
        } catch (InterruptedException e) { // 用户中断：不让命令继续运行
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
