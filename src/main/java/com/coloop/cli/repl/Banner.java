package com.coloop.cli.repl;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import com.coloop.cli.term.Ansi;

/**
 * {@code coloop chat} 的欢迎横幅（CodeBuddy CLI 风格）：圆角边框，左侧 logo，右侧是使用提示 / 最近输入 / 模型与工作区。
 * 终端宽度小于 {@link #NARROW_WIDTH} 列时不显示 logo 列。
 */
final class Banner {
    static final String[] LOGO = {
            "    ██████████    ",
            "  ███        ███  ",
            " ██    ████    ██ ",
            " ██   ██  ██   ██ ",
            " ██    ████    ██ ",
            "  ███        ██▶  ",
            "    ██████████    "};
    static final List<String> TIPS = List.of(
            "在工作区放一个 AGENTS.md 写项目约定，Coloop 会自动读取",
            "/model 切换模型 · /resume 恢复会话 · /compact 压缩上下文 · /help 帮助",
            "说“记住…”跨会话生效（/memory 查看）· 技能放在 ~/.coloop-java/skills（/skills 查看）");
    static final int NARROW_WIDTH = 72;
    static final int LOGO_COL = 26;

    private Banner() {
    }

    /** 从 JLine 历史文件取最近的不重复输入，最新的在前。 */
    static List<String> recentActivity(Path historyFile, int limit) {
        List<String> lines;
        try {
            lines = Files.readAllLines(historyFile, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return List.of();
        }
        Set<String> seen = new LinkedHashSet<>();
        for (int i = lines.size() - 1; i >= 0 && seen.size() < limit; i--) {
            String raw = lines.get(i);
            int colon = raw.indexOf(':'); // 格式："<毫秒时间戳>:<内容>"
            String entry = (colon > 0 && raw.substring(0, colon).chars().allMatch(Character::isDigit) ? raw.substring(colon + 1) : raw)
                    .replace("\\n", " ").replace("\\\\", "\\");
            String line = String.join(" ", entry.trim().split("\\s+"));
            if (!line.isEmpty()) {
                seen.add(line);
            }
        }
        return new ArrayList<>(seen);
    }

    static String shortPath(Path path, int max) {
        String text = path.toString();
        String home = System.getProperty("user.home");
        if (text.equals(home) || text.startsWith(home + "/")) {
            text = "~" + text.substring(home.length());
        }
        if (Ansi.width(text) <= max) {
            return text;
        }
        return max > 1 ? "…" + text.substring(Math.max(0, text.length() - (max - 1))) : "…";
    }

    static List<String> render(String version, String status, Path workspace, List<String> recent, int width) {
        boolean wide = width >= NARROW_WIDTH;
        int inner = width - 4; // "│ " + 内容 + " │"
        int right = wide ? inner - LOGO_COL - 3 : inner; // 减去 logo 列和 " │ "
        List<String> rows = new ArrayList<>();
        rows.add(Ansi.boldBlue(Ansi.pad("Tips for getting started", right)));
        TIPS.forEach(t -> rows.add(Ansi.pad(t, right)));
        rows.add(Ansi.muted("─".repeat(right)));
        rows.add(Ansi.boldBlue(Ansi.pad("Recent activity", right)));
        if (recent.isEmpty()) {
            rows.add(Ansi.muted(Ansi.pad("暂无记录", right)));
        } else {
            recent.forEach(r -> rows.add(Ansi.pad(r, right)));
        }
        rows.add(Ansi.muted("─".repeat(right)));
        rows.add(Ansi.muted(Ansi.pad(status, right)));
        rows.add(Ansi.muted(Ansi.pad(shortPath(workspace, Math.max(10, right)), right)));

        List<String> out = new ArrayList<>();
        String title = " Coloop v" + version + " ";
        out.add(Ansi.blue("╭───") + Ansi.boldBlue(title) + Ansi.blue("─".repeat(Math.max(0, width - 5 - Ansi.width(title))) + "╮"));
        int top = (rows.size() - LOGO.length) / 2;
        for (int i = 0; i < rows.size(); i++) {
            String body;
            if (wide) {
                int li = i - top;
                String logo = li >= 0 && li < LOGO.length ? LOGO[li] : "";
                int left = (LOGO_COL - Ansi.width(logo)) / 2;
                String cell = " ".repeat(left) + logo + " ".repeat(LOGO_COL - left - Ansi.width(logo));
                body = Ansi.boldBlue(cell) + " " + Ansi.muted("│") + " " + rows.get(i);
            } else {
                body = rows.get(i);
            }
            out.add(Ansi.blue("│") + " " + body + " " + Ansi.blue("│"));
        }
        out.add(Ansi.blue("╰" + "─".repeat(Math.max(0, width - 2)) + "╯"));
        return out;
    }

    static void print(Screen screen, String version, String status, Path workspace, Path historyFile) {
        int width = Math.min(screen.width() - 1, 120);
        render(version, status, workspace, recentActivity(historyFile, 3), Math.max(40, width)).forEach(screen::println);
        screen.println();
    }
}
