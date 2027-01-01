package com.coloop.cli.repl;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;

import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;

import com.coloop.cli.term.Ansi;

/**
 * REPL 的输出目标：stdin/stdout 是 TTY 时用 JLine 系统终端，否则（管道、测试）用普通 stdout。
 * 写入是串行的：流式增量与工具行可能来自多个线程。
 */
public final class Screen implements AutoCloseable {
    private final Terminal terminal;
    private final PrintWriter out;
    private final boolean interactive;

    private Screen(Terminal terminal, PrintWriter out) {
        this.terminal = terminal;
        this.out = out;
        this.interactive = terminal != null;
    }

    public static Screen open() {
        java.io.Console c = System.console();
        if (c != null && c.isTerminal()) {
            try {
                Terminal t = TerminalBuilder.builder().system(true).encoding(StandardCharsets.UTF_8).build();
                return new Screen(t, t.writer());
            } catch (IOException | RuntimeException e) {
                // 退回到普通输出
            }
        }
        Ansi.setEnabled(false);
        return new Screen(null, new PrintWriter(System.out, true, StandardCharsets.UTF_8));
    }

    /** 输出到 {@code out} 的纯文本屏幕（测试用）。 */
    public static Screen plain(PrintWriter out) {
        return new Screen(null, out);
    }

    public boolean interactive() {
        return interactive;
    }

    public Terminal terminal() {
        return terminal;
    }

    public int width() {
        int w = terminal != null ? terminal.getWidth() : 0;
        return w > 0 ? w : 100;
    }

    public synchronized void print(String s) {
        out.print(s);
        out.flush();
    }

    public synchronized void println(String s) {
        out.print(s);
        out.print('\n');
        out.flush();
    }

    public void println() {
        println("");
    }

    /** 上移 {@code lines} 行并清除到屏幕末尾（仅交互模式）。 */
    public synchronized void eraseUp(int lines) {
        if (interactive && lines > 0) {
            out.print("\u001b[" + lines + "A\r\u001b[J");
            out.flush();
        }
    }

    /** 一个 {@code cols} 列宽的逻辑行在本终端上占几行。 */
    public int rows(int cols) {
        return Math.max(1, (cols + width() - 1) / width());
    }

    @Override
    public void close() {
        if (terminal != null) {
            try {
                terminal.close();
            } catch (IOException ignored) {
                // 反正要关闭了
            }
        }
    }
}
