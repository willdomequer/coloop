package com.coloop.cli.repl;

import java.io.IOException;
import java.util.function.Supplier;

import org.jline.terminal.Attributes;
import org.jline.terminal.Terminal;
import org.jline.utils.NonBlockingReader;

/**
 * Agent 运行期间监听终端上单独的 Esc 键（CodeBuddy 风格的中断）。终端处于无回显的 raw 模式，
 * 避免随手输入打乱流式回复；方向键 / 功能键（{@code ESC [ …}、{@code ESC O …}）不算 Esc。
 * Ctrl+C 仍会触发 SIGINT（ISIG 保持开启）。
 */
final class EscWatcher {
    private static final int ESC = 27;

    private final Terminal terminal;
    private final Runnable onEscape;
    private Attributes saved;
    private Thread thread;
    private volatile boolean active;

    EscWatcher(Terminal terminal, Runnable onEscape) {
        this.terminal = terminal;
        this.onEscape = onEscape;
    }

    static boolean hasBareEscape(int[] data, int len) {
        for (int i = 0; i < len; i++) {
            if (data[i] == ESC && (i + 1 == len || (data[i + 1] != '[' && data[i + 1] != 'O'))) {
                return true;
            }
        }
        return false;
    }

    synchronized void start() {
        if (active || terminal == null) {
            return;
        }
        saved = terminal.enterRawMode();
        active = true;
        thread = Thread.ofVirtual().name("esc-watcher").start(this::watch);
    }

    synchronized void stop() {
        if (!active) {
            return;
        }
        active = false;
        try {
            thread.join(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        terminal.setAttributes(saved);
    }

    /** 暂时把终端交给其他交互（审批选择器、clarify 提问）。 */
    <T> T paused(Supplier<T> body) {
        boolean was;
        synchronized (this) {
            was = active;
            stop();
        }
        try {
            return body.get();
        } finally {
            if (was) {
                start();
            }
        }
    }

    private void watch() {
        NonBlockingReader in = terminal.reader();
        int[] buf = new int[64];
        while (active) {
            try {
                int c = in.read(100);
                if (c < 0) {
                    if (c == -1) {
                        return;
                    }
                    continue; // 超时：重新检查 `active`
                }
                int n = 0;
                buf[n++] = c;
                int next;
                while (n < buf.length && (next = in.read(15)) >= 0) { // 读完按键序列剩余部分（如有）
                    buf[n++] = next;
                }
                if (hasBareEscape(buf, n)) {
                    onEscape.run();
                }
            } catch (IOException e) {
                return;
            }
        }
    }
}
