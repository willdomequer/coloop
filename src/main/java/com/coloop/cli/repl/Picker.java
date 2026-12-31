package com.coloop.cli.repl;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import org.jline.terminal.Attributes;
import org.jline.terminal.Terminal;
import org.jline.utils.NonBlockingReader;

import com.coloop.cli.term.Ansi;

/**
 * 行内列表选择器（非全屏）：↑↓ / j k / Tab 移动，1–9 直接选择，Enter 确认，Esc / q / Ctrl+C 取消。
 * 结束后列表被擦除；返回所选下标，取消时返回 null。
 */
public final class Picker {
    public record Row(String label, String meta) {
        public Row(String label) {
            this(label, "");
        }
    }

    private static final int ESC = 27;

    private Picker() {
    }

    public static Integer pick(Screen screen, String title, List<Row> rows, int initial) {
        Terminal t = screen.terminal();
        if (t == null || rows.isEmpty()) {
            return null;
        }
        int[] sel = {Math.max(0, Math.min(initial, rows.size() - 1))};
        Attributes saved = t.enterRawMode();
        int drawn = 0;
        try {
            screen.print("\u001b[?25l"); // 隐藏光标
            NonBlockingReader in = t.reader();
            while (true) {
                screen.eraseUp(drawn);
                List<String> lines = render(title, rows, sel[0], screen.width());
                screen.print(String.join("\n", lines) + "\n");
                drawn = lines.size();
                int c = in.read();
                if (c == -1) {
                    return null;
                }
                switch (c) {
                    case ESC -> {
                        int n = in.read(40);
                        if (n == '[' || n == 'O') {
                            int k = in.read(40);
                            if (k == 'A') {
                                sel[0] = (sel[0] - 1 + rows.size()) % rows.size();
                            } else if (k == 'B') {
                                sel[0] = (sel[0] + 1) % rows.size();
                            }
                        } else {
                            return null; // 单独的 Esc
                        }
                    }
                    case 'k' -> sel[0] = (sel[0] - 1 + rows.size()) % rows.size();
                    case 'j', '\t' -> sel[0] = (sel[0] + 1) % rows.size();
                    case '\r', '\n' -> {
                        return sel[0];
                    }
                    case 'q', 3 -> {
                        return null;
                    }
                    default -> {
                        if (c >= '1' && c <= '9' && c - '1' < rows.size()) {
                            return c - '1';
                        }
                    }
                }
            }
        } catch (IOException e) {
            return null;
        } finally {
            screen.eraseUp(drawn);
            screen.print("\u001b[?25h");
            t.setAttributes(saved);
        }
    }

    static List<String> render(String title, List<Row> rows, int sel, int width) {
        int max = Math.max(10, width - 1); // 绝不折行：重绘依赖行数计算
        List<String> out = new ArrayList<>();
        out.add(Ansi.bold(Ansi.fit(title, max)));
        for (int i = 0; i < rows.size(); i++) {
            Row r = rows.get(i);
            String head = (i == sel ? "❯ " : "  ") + (i + 1) + ". " + r.label();
            String headFit = Ansi.fit(head, max);
            String line = i == sel ? Ansi.boldBlue(headFit) : headFit;
            int room = max - Ansi.width(headFit) - 2;
            if (r.meta() != null && !r.meta().isEmpty() && room > 3) {
                line += "  " + Ansi.muted(Ansi.fit(r.meta(), room));
            }
            out.add(line);
        }
        out.add(Ansi.muted("↑↓ 选择 · Enter 确认 · Esc 取消"));
        return out;
    }
}
