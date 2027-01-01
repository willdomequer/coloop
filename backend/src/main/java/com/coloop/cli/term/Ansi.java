package com.coloop.cli.term;

import java.util.regex.Pattern;

import org.jline.utils.WCWidth;

/** ANSI 样式（stdout 不是终端或设置了 NO_COLOR 时关闭）与显示宽度工具（正确处理中日韩宽字符）。 */
public final class Ansi {
    private static final Pattern CSI = Pattern.compile("\u001b\\[[0-9;?]*[A-Za-z]");
    private static final boolean TRUECOLOR = System.getenv("COLORTERM") != null
            && System.getenv("COLORTERM").toLowerCase().matches("truecolor|24bit");
    private static volatile boolean enabled = detect();

    private Ansi() {
    }

    static boolean detect() {
        java.io.Console c = System.console();
        return System.getenv("NO_COLOR") == null && c != null && c.isTerminal();
    }

    public static boolean enabled() {
        return enabled;
    }

    public static void setEnabled(boolean on) {
        enabled = on;
    }

    private static String wrap(String code, String s) {
        return enabled ? "\u001b[" + code + "m" + s + "\u001b[0m" : s;
    }

    public static String dim(String s) {
        return wrap("2", s);
    }

    public static String bold(String s) {
        return wrap("1", s);
    }

    public static String red(String s) {
        return wrap("31", s);
    }

    public static String green(String s) {
        return wrap("32", s);
    }

    public static String yellow(String s) {
        return wrap("33", s);
    }

    /** 强调色（#8ec5ff）。 */
    public static String blue(String s) {
        return wrap(TRUECOLOR ? "38;2;142;197;255" : "38;5;117", s);
    }

    public static String boldBlue(String s) {
        return wrap(TRUECOLOR ? "1;38;2;142;197;255" : "1;38;5;117", s);
    }

    /** 弱化的灰色（#7a8696）。 */
    public static String muted(String s) {
        return wrap(TRUECOLOR ? "38;2;122;134;150" : "38;5;102", s);
    }

    public static String strip(String s) {
        return CSI.matcher(s).replaceAll("");
    }

    /** {@code s} 在终端中占的列数（忽略转义序列，中日韩宽字符算 2 列）。 */
    public static int width(String s) {
        String plain = strip(s);
        int w = 0;
        for (int i = 0; i < plain.length(); ) {
            int cp = plain.codePointAt(i);
            w += Math.max(0, WCWidth.wcwidth(cp));
            i += Character.charCount(cp);
        }
        return w;
    }

    /** 把纯文本截到最多 {@code max} 列，被截断时以 "…" 结尾。 */
    public static String fit(String plain, int max) {
        if (max <= 0) {
            return "";
        }
        if (width(plain) <= max) {
            return plain;
        }
        StringBuilder sb = new StringBuilder();
        int w = 0;
        for (int i = 0; i < plain.length(); ) {
            int cp = plain.codePointAt(i);
            int cw = Math.max(0, WCWidth.wcwidth(cp));
            if (w + cw > max - 1) {
                break;
            }
            sb.appendCodePoint(cp);
            w += cw;
            i += Character.charCount(cp);
        }
        return sb.append('…').toString();
    }

    /** 用空格把纯文本补齐到正好 {@code cols} 列（过长则截断）。 */
    public static String pad(String plain, int cols) {
        String f = fit(plain, cols);
        return f + " ".repeat(Math.max(0, cols - width(f)));
    }
}
