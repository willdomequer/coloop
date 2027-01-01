package com.coloop.cli.repl;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import com.coloop.agent.model.UsageMeter;
import com.coloop.cli.term.Ansi;

/** 退出 {@code coloop chat} 时打印的汇总（CodeBuddy 风格）：耗时、代码改动、token 用量、如何恢复会话。 */
final class ExitSummary {
    static final int LABEL_WIDTH = 23; // "Total duration (wall): " 的宽度：让各值对齐成一列

    private ExitSummary() {
    }

    static String duration(double seconds) {
        if (seconds < 60) {
            return String.format("%.1fs", seconds);
        }
        long minutes = (long) (seconds / 60);
        double secs = seconds - minutes * 60;
        if (minutes < 60) {
            return String.format("%dm %.1fs", minutes, secs);
        }
        return String.format("%dh %dm %ds", minutes / 60, minutes % 60, (long) secs);
    }

    static String usage(UsageMeter.ModelUsage m) {
        return String.format("%,d input, %,d output, %,d cache read, %,d cache write", m.getInputTokens(),
                m.getOutputTokens(), m.getCacheReadTokens(), m.getCacheWriteTokens());
    }

    /**
     * {@code sessionId}：当前会话（若已保存）；{@code canContinue}：{@code -c} 能否找到会话。
     * 工作区与当前目录不同时附加 {@code -w}。
     */
    static String build(UsageMeter meter, double wallSeconds, String sessionId, boolean canContinue, Path workspace) {
        StringBuilder out = new StringBuilder();
        row(out, "Total duration (API):", duration(meter.getApiSeconds()));
        row(out, "Total duration (wall):", duration(wallSeconds));
        row(out, "Total code changes:", String.format("%,d lines added, %,d lines removed", meter.getLinesAdded(),
                meter.getLinesRemoved()));
        Map<String, UsageMeter.ModelUsage> models = new LinkedHashMap<>();
        meter.getByModel().forEach((k, v) -> {
            if (v.getRequests() > 0 || v.getInputTokens() > 0 || v.getOutputTokens() > 0) {
                models.put(k, v);
            }
        });
        if (models.isEmpty()) {
            row(out, "Usage by model:", "0 input, 0 output, 0 cache read, 0 cache write");
        } else {
            out.append(Ansi.dim("Usage by model:")).append('\n');
            int w = models.keySet().stream().mapToInt(String::length).max().orElse(0) + 1;
            models.forEach((spec, m) -> out.append(Ansi.dim("    " + String.format("%-" + w + "s", spec + ":") + "  "))
                    .append(usage(m)).append('\n'));
        }
        String ws = "";
        if (workspace != null && !workspace.toAbsolutePath().normalize().equals(Path.of("").toAbsolutePath().normalize())) {
            ws = " -w " + shellQuote(workspace.toString());
        }
        if (sessionId != null || canContinue) {
            out.append('\n');
        }
        if (sessionId != null) {
            out.append(Ansi.dim("To resume this session: ")).append("coloop chat --resume=").append(sessionId).append(ws).append('\n');
        }
        if (canContinue) {
            out.append(Ansi.dim(sessionId != null ? "or resume last session: " : "To resume last session: "))
                    .append("coloop chat -c").append(ws).append('\n');
        }
        return out.toString();
    }

    private static void row(StringBuilder out, String label, String value) {
        out.append(Ansi.dim(String.format("%-" + LABEL_WIDTH + "s", label))).append(value).append('\n');
    }

    static String shellQuote(String s) {
        return s.matches("[A-Za-z0-9_./:=@%+-]+") ? s : "'" + s.replace("'", "'\"'\"'") + "'";
    }
}
