package com.coloop.cli.repl;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import org.jline.keymap.KeyMap;
import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.Reference;
import org.jline.reader.UserInterruptException;
import org.jline.reader.impl.DefaultParser;

import com.coloop.cli.term.Ansi;

/**
 * CodeBuddy CLI 风格的输入行：上方一条分隔线（右端嵌入提示：模型 · 模式 · 按键）、下方 {@code › } 提示符。
 * 回车后输入框被擦除，改为回显消息。输入 {@code /} 会列出斜杠命令；空行上连按两次 Ctrl+D 退出（第一次后提示再按一次），Ctrl+C 退出。
 * 没有 TTY 时按行从 stdin 读取。
 */
final class InputBox {
    static final String EXIT_HINT = "Press ctrl + D again to exit";
    static final long EXIT_CONFIRM_MS = 1000;

    private final Screen screen;
    private final LineReader reader;
    private final BufferedReader plain;
    private final SlashCompleter completer;

    InputBox(Screen screen, Path historyFile, SlashCompleter completer) {
        this.screen = screen;
        this.completer = completer;
        if (screen.interactive()) {
            DefaultParser parser = new DefaultParser();
            parser.setEscapeChars(null); // 反斜杠和引号是消息内容，不是 shell 语法
            reader = LineReaderBuilder.builder().terminal(screen.terminal()).appName("coloop").completer(completer)
                    .parser(parser).variable(LineReader.HISTORY_FILE, historyFile).variable(LineReader.HISTORY_SIZE, 2000)
                    .variable(LineReader.LIST_MAX, 50)
                    .option(LineReader.Option.DISABLE_EVENT_EXPANSION, true) // "!" 只是普通字符
                    .option(LineReader.Option.AUTO_LIST, true).option(LineReader.Option.AUTO_MENU, true)
                    .option(LineReader.Option.INSERT_TAB, false).build();
            reader.getWidgets().put("coloop-slash", () -> {
                reader.getBuffer().write('/');
                if ("/".equals(reader.getBuffer().toString())) {
                    reader.callWidget(LineReader.LIST_CHOICES); // 立即打开命令菜单
                }
                return true;
            });
            reader.getKeyMaps().get(LineReader.MAIN).bind(new Reference("coloop-slash"), KeyMap.translate("/"));
            plain = null;
        } else {
            reader = null;
            plain = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        }
    }

    /** 下一条消息（已解析斜杠命令前缀）；用户要退出时返回 null。 */
    String read(String hint) {
        if (reader == null) {
            try {
                String line = plain.readLine();
                return line == null ? null : completer.resolve(line.strip());
            } catch (IOException e) {
                return null;
            }
        }
        long armed = 0;
        while (true) {
            int width = Math.max(10, screen.width() - 1);
            boolean confirming = System.currentTimeMillis() < armed;
            // 提示嵌在上方分隔线的右端：多行提示符下 JLine 的右侧提示放不下
            String tip = Ansi.fit(confirming ? EXIT_HINT : hint, Math.max(0, width - 8));
            String label = tip.isEmpty() ? "" : " " + (confirming ? Ansi.bold(tip) : Ansi.muted(tip)) + " ";
            String prompt = Ansi.blue("─".repeat(Math.max(2, width - Ansi.width(label) - 2))) + label + Ansi.blue("──")
                    + "\n" + Ansi.boldBlue("› ");
            String text;
            try {
                text = reader.readLine(prompt);
            } catch (UserInterruptException e) {
                screen.eraseUp(2);
                return null;
            } catch (EndOfFileException e) {
                screen.eraseUp(2);
                if (confirming) {
                    return null;
                }
                // 第一次 Ctrl+D：下次读取时显示"再按一次退出"的提示（输入任意内容或回车即恢复正常提示）
                armed = System.currentTimeMillis() + EXIT_CONFIRM_MS;
                continue;
            }
            screen.eraseUp(1 + screen.rows(2 + Ansi.width(text)));
            return completer.resolve(text.strip());
        }
    }

    /** 读取一条自由文本回答（clarify）；取消时返回 null。 */
    String ask(String prompt) {
        if (reader == null) {
            return read("");
        }
        try {
            String s = reader.readLine(Ansi.boldBlue(prompt));
            return s == null || s.isBlank() ? null : s.strip();
        } catch (UserInterruptException | EndOfFileException e) {
            return null;
        }
    }
}
