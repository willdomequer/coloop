package com.coloop.security;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shell command safety rules: quote-aware segments → hardline / danger / safe.
 * <ul>
 *   <li>hardline: refused in every permission mode (never even asked)</li>
 *   <li>danger: needs human approval unless the mode is {@code full}</li>
 *   <li>safe: runs without approval in {@code auto} mode</li>
 * </ul>
 * This is static pattern matching, not a sandbox.
 */
public final class CommandRules {
    private static final Pattern ENV_ASSIGN = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*=");
    private static final Pattern REDIRECT = Pattern.compile("(?:\\d|&)?>>?\\s*([^\\s;&|]+)");
    private static final Pattern FORK_BOMB = Pattern.compile(":\\s*\\(\\s*\\)\\s*\\{[^}]*:\\s*\\|\\s*[^}]*&");
    private static final Pattern SUBST = Pattern.compile("\\$\\(([^()]*)\\)|`([^`]*)`");
    private static final Pattern DEV_TARGET = Pattern.compile("^/dev/(sd|disk|rdisk|nvme|hd|mmcblk|md|mapper|ada)");

    private static final Set<String> SHELLS = Set.of("sh", "bash", "zsh", "dash", "ksh", "fish");
    private static final Set<String> WRAPPERS = Set.of("sudo", "doas", "env", "command", "nohup", "nice", "time", "exec", "builtin");
    private static final Set<String> DOWNLOADERS = Set.of("curl", "wget", "fetch");
    private static final Set<String> HOME_TARGETS = Set.of("/", "/*", "~", "~/", "~/*", "$HOME", "$HOME/", "$HOME/*", "${HOME}", "${HOME}/*");
    private static final Set<String> DELETERS = Set.of("rm", "rmdir", "unlink", "shred", "truncate");
    private static final Set<String> MUTATORS = Set.of("mv", "chmod", "chown", "chgrp");
    private static final Set<String> KILLERS = Set.of("kill", "pkill", "killall");
    private static final Set<String> PKG = Set.of("pip", "pip3", "pipx", "npm", "pnpm", "yarn", "brew", "apt", "apt-get", "gem", "cargo", "conda");
    private static final Set<String> POWER = Set.of("shutdown", "reboot", "halt", "poweroff");
    private static final Set<String> INTERPRETERS = Set.of("python", "python3", "perl", "ruby", "node");

    private CommandRules() {
    }

    record Segment(String text, String separator) {
    }

    /** Split on &&, ||, ;, |, &amp; and newlines while respecting quotes. */
    static List<Segment> splitWithSeparators(String command) {
        List<Segment> segs = new ArrayList<>();
        StringBuilder buf = new StringBuilder();
        Character quote = null;
        int n = command.length();
        int i = 0;
        while (i < n) {
            char ch = command.charAt(i);
            if (quote != null) {
                buf.append(ch);
                if (ch == '\\' && quote == '"' && i + 1 < n) {
                    buf.append(command.charAt(++i));
                } else if (ch == quote) {
                    quote = null;
                }
                i++;
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
                buf.append(ch);
                i++;
                continue;
            }
            if (ch == '\\' && i + 1 < n) {
                buf.append(ch).append(command.charAt(i + 1));
                i += 2;
                continue;
            }
            if (i + 1 < n && (command.startsWith("&&", i) || command.startsWith("||", i))) {
                segs.add(new Segment(buf.toString(), command.substring(i, i + 2)));
                buf.setLength(0);
                i += 2;
                continue;
            }
            if (";|&\n".indexOf(ch) >= 0) {
                segs.add(new Segment(buf.toString(), String.valueOf(ch)));
                buf.setLength(0);
                i++;
                continue;
            }
            buf.append(ch);
            i++;
        }
        segs.add(new Segment(buf.toString(), ""));
        return segs.stream().filter(s -> !s.text().isBlank()).map(s -> new Segment(s.text().strip(), s.separator())).toList();
    }

    public static List<String> splitSegments(String command) {
        return splitWithSeparators(command).stream().map(Segment::text).toList();
    }

    /** POSIX shlex.split; unbalanced quotes fall back to whitespace splitting. */
    static List<String> tokenize(String s) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inToken = false;
        int i = 0;
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) {
                if (inToken) {
                    out.add(cur.toString());
                    cur.setLength(0);
                    inToken = false;
                }
                i++;
            } else if (c == '\'') {
                int end = s.indexOf('\'', i + 1);
                if (end < 0) {
                    return Arrays.asList(s.trim().split("\\s+"));
                }
                cur.append(s, i + 1, end);
                inToken = true;
                i = end + 1;
            } else if (c == '"') {
                i++;
                boolean closed = false;
                while (i < n) {
                    char d = s.charAt(i);
                    if (d == '\\' && i + 1 < n && "\\\"$`\n".indexOf(s.charAt(i + 1)) >= 0) {
                        cur.append(s.charAt(i + 1));
                        i += 2;
                    } else if (d == '"') {
                        closed = true;
                        i++;
                        break;
                    } else {
                        cur.append(d);
                        i++;
                    }
                }
                if (!closed) {
                    return Arrays.asList(s.trim().split("\\s+"));
                }
                inToken = true;
            } else if (c == '\\' && i + 1 < n) {
                cur.append(s.charAt(i + 1));
                inToken = true;
                i += 2;
            } else {
                cur.append(c);
                inToken = true;
                i++;
            }
        }
        if (inToken) {
            out.add(cur.toString());
        }
        return out;
    }

    private static boolean isHomeOrRoot(String target) {
        String t = target.strip();
        String stripped = t.replaceAll("/+$", "");
        return HOME_TARGETS.contains(t) || stripped.isEmpty() || stripped.equals("~") || stripped.equals("$HOME");
    }

    /** Like Python's Path.resolve(): follows symlinks of the existing part (e.g. /tmp → /private/tmp). */
    static Path realish(Path p) {
        Path abs = p.toAbsolutePath().normalize();
        Path existing = abs;
        while (existing != null && !Files.exists(existing)) {
            existing = existing.getParent();
        }
        if (existing == null) {
            return abs;
        }
        try {
            return existing.toRealPath().resolve(existing.relativize(abs)).normalize();
        } catch (IOException e) {
            return abs;
        }
    }

    private static boolean outsideWorkspace(String target, Path workspace) {
        if (target.isEmpty() || target.startsWith("&") || target.startsWith("/dev/null") || target.equals("-")) {
            return false;
        }
        if (target.startsWith("~") || target.startsWith("$HOME") || target.startsWith("${HOME}")) {
            return true;
        }
        Path p = Path.of(target);
        if (!p.isAbsolute()) {
            return false;
        }
        Path ws = realish(workspace != null ? workspace : Path.of(""));
        return !realish(p).startsWith(ws);
    }

    private static String baseName(String t) {
        int i = t.lastIndexOf('/');
        return i >= 0 ? t.substring(i + 1) : t;
    }

    record Unwrapped(String cmd, List<String> args, boolean sudo) {
    }

    /** Skip env assignments and wrapper commands (sudo, env, nohup …). */
    static Unwrapped unwrap(List<String> tokens) {
        int i = 0;
        boolean sudo = false;
        while (i < tokens.size()) {
            String t = tokens.get(i);
            if (ENV_ASSIGN.matcher(t).find()) {
                i++;
                continue;
            }
            String base = baseName(t);
            if (WRAPPERS.contains(base)) {
                sudo |= base.equals("sudo") || base.equals("doas");
                i++;
                while (i < tokens.size() && tokens.get(i).startsWith("-")) {
                    i++;
                }
                continue;
            }
            return new Unwrapped(base, tokens.subList(i + 1, tokens.size()), sudo);
        }
        return new Unwrapped("", List.of(), sudo);
    }

    private static RuleMatch danger(String rule, String reason) {
        return new RuleMatch(RuleMatch.DANGER, rule, reason);
    }

    private static RuleMatch hardline(String rule, String reason) {
        return new RuleMatch(RuleMatch.HARDLINE, rule, reason);
    }

    private static RuleMatch checkSegment(String seg, List<String> tokens, Path workspace) {
        Matcher m = REDIRECT.matcher(seg);
        while (m.find()) {
            String target = m.group(1).replaceAll("^['\"]+|['\"]+$", "");
            if (DEV_TARGET.matcher(target).find()) {
                return hardline("device_write", "写入设备文件 " + target);
            }
            if (outsideWorkspace(target, workspace)) {
                return danger("write_outside", "重定向写入工作区外：" + target);
            }
        }
        Unwrapped u = unwrap(tokens);
        String cmd = u.cmd();
        List<String> args = u.args();
        if (cmd.isEmpty()) {
            return RuleMatch.DEFAULT;
        }
        if (cmd.startsWith("mkfs")) {
            return hardline("mkfs", "格式化文件系统");
        }
        if (POWER.contains(cmd)) {
            return hardline("system_power", "系统电源命令：" + cmd);
        }
        if (cmd.equals("diskutil") && !args.isEmpty()
                && Set.of("eraseDisk", "eraseVolume", "zeroDisk", "partitionDisk").contains(args.getFirst())) {
            return hardline("diskutil", "抹除磁盘");
        }
        if (cmd.equals("dd") && args.stream().anyMatch(a -> a.startsWith("of=/dev/"))) {
            return hardline("dd_device", "dd 写入设备文件");
        }
        if (cmd.equals("chmod") && args.stream().anyMatch(a -> a.equals("-R") || a.equals("--recursive"))
                && args.stream().anyMatch(CommandRules::isHomeOrRoot)
                && args.stream().anyMatch(a -> Set.of("777", "0777", "a+rwx").contains(a))) {
            return hardline("chmod_root", "递归开放根目录权限");
        }
        if (SHELLS.contains(cmd) && args.contains("-c")) {
            int k = args.indexOf("-c");
            if (k + 1 < args.size()) {
                RuleMatch inner = analyze(args.get(k + 1), workspace);
                if (!inner.verdict().equals(RuleMatch.SAFE)) {
                    return inner;
                }
            }
        }
        if (cmd.equals("eval") && !args.isEmpty()) {
            RuleMatch inner = analyze(String.join(" ", args), workspace);
            if (!inner.verdict().equals(RuleMatch.SAFE)) {
                return inner;
            }
        }
        if (DELETERS.contains(cmd)) {
            List<String> targets = args.stream().filter(a -> !a.startsWith("-")).toList();
            boolean recursive = cmd.equals("rm") && args.stream().anyMatch(a -> a.equals("-r") || a.equals("-R")
                    || a.equals("--recursive") || (a.startsWith("-") && !a.startsWith("--") && (a.contains("r") || a.contains("R"))));
            if (targets.stream().anyMatch(CommandRules::isHomeOrRoot)) {
                return hardline("rm_root", "递归删除根目录或家目录");
            }
            if (recursive && targets.contains("..")) {
                return hardline("rm_parent", "递归删除上级目录");
            }
            if (recursive && targets.stream().anyMatch(t -> Set.of("*", "./", ".").contains(t))) {
                return danger("rm_wildcard", "删除整个当前目录的内容");
            }
            if (targets.isEmpty()) {
                return danger("rm", cmd + " 未指定目标");
            }
            return danger("rm", "删除文件：" + String.join(" ", targets.subList(0, Math.min(3, targets.size()))));
        }
        if (cmd.equals("find") && (args.contains("-delete") || args.contains("-exec"))) {
            return danger("find_delete", "find 删除文件或执行命令");
        }
        if (cmd.equals("xargs")) {
            String sub = args.stream().filter(a -> !a.startsWith("-")).findFirst().orElse("");
            String b = baseName(sub);
            if (!sub.isEmpty() && (DELETERS.contains(b) || MUTATORS.contains(b) || SHELLS.contains(b))) {
                return danger("xargs", "xargs 调用 " + sub);
            }
        }
        if (PKG.contains(cmd)) {
            String first = args.isEmpty() ? "" : args.getFirst();
            if (Set.of("pip", "pip3", "pipx").contains(cmd) && Set.of("install", "uninstall").contains(first)) {
                return danger("pip_install", "pip " + first + " 修改 Python 环境");
            }
            boolean global = args.contains("-g") || args.contains("--global") || (cmd.equals("yarn") && args.contains("global"));
            boolean installs = args.stream().anyMatch(a -> Set.of("install", "i", "add", "uninstall", "remove", "rm").contains(a));
            if (Set.of("npm", "pnpm", "yarn").contains(cmd) && global && (installs || cmd.equals("yarn"))) {
                return danger("npm_global", cmd + " 全局安装");
            }
            if (cmd.equals("brew") && Set.of("install", "uninstall", "upgrade", "reinstall").contains(first)) {
                return danger("brew_install", "brew " + first + " 修改系统软件");
            }
            if (Set.of("apt", "apt-get").contains(cmd)
                    && Set.of("install", "remove", "purge", "upgrade", "dist-upgrade", "autoremove").contains(first)) {
                return danger("apt", cmd + " " + first + " 修改系统软件");
            }
            if (Set.of("gem", "cargo", "conda").contains(cmd) && Set.of("install", "uninstall", "remove").contains(first)) {
                return danger(cmd + "_install", cmd + " " + first + " 安装/卸载软件包");
            }
        }
        if (cmd.equals("git") && !args.isEmpty()) {
            String sub = args.stream().filter(a -> !a.startsWith("-")).findFirst().orElse("");
            if (sub.equals("push") && args.stream().anyMatch(a -> a.equals("--force") || a.equals("-f")
                    || a.equals("--delete") || a.startsWith("--force-with-lease"))) {
                return danger("git_force_push", "git 强制推送");
            }
            if (sub.equals("reset") && args.contains("--hard")) {
                return danger("git_reset_hard", "git reset --hard 丢弃本地改动");
            }
            if (sub.equals("clean")) {
                return danger("git_clean", "git clean 删除未跟踪文件");
            }
            if (sub.equals("branch") && args.contains("-D")) {
                return danger("git_branch_delete", "git 强制删除分支");
            }
            if (sub.equals("checkout") && args.contains("--")) {
                List<String> after = args.subList(args.indexOf("--") + 1, args.size());
                if (!after.isEmpty() && Set.of(".", "*", ":/").contains(after.getFirst())) {
                    return danger("git_discard", "git checkout -- " + after.getFirst() + " 丢弃改动");
                }
            }
        }
        if (MUTATORS.contains(cmd)) {
            return danger(cmd, "修改文件/权限：" + cmd);
        }
        if (KILLERS.contains(cmd)) {
            return danger(cmd, "终止进程：" + cmd);
        }
        if (u.sudo()) {
            return danger("sudo", "使用 sudo 提权执行");
        }
        return RuleMatch.DEFAULT;
    }

    /** Highest-severity match across all segments of a shell command (command substitutions included). */
    public static RuleMatch analyze(String command, Path workspace) {
        if (command == null || command.isBlank()) {
            return RuleMatch.DEFAULT;
        }
        if (FORK_BOMB.matcher(command).find()) {
            return hardline("fork_bomb", "fork 炸弹");
        }
        RuleMatch best = RuleMatch.DEFAULT;
        Matcher sm = SUBST.matcher(command);
        while (sm.find()) {
            String inner = sm.group(1) != null ? sm.group(1) : sm.group(2);
            RuleMatch r = analyze(inner == null ? "" : inner, workspace);
            if (r.rank() > best.rank()) {
                best = r;
            }
            if (best.verdict().equals(RuleMatch.HARDLINE)) {
                return best;
            }
        }
        List<Segment> parts = splitWithSeparators(command);
        List<List<String>> tokens = parts.stream().map(p -> tokenize(p.text())).toList();
        for (int i = 0; i < parts.size(); i++) {
            List<String> tk = tokens.get(i);
            if (tk.isEmpty()) {
                continue;
            }
            RuleMatch m = checkSegment(parts.get(i).text(), tk, workspace);
            if (m.rank() > best.rank()) {
                best = m;
            }
            if (best.verdict().equals(RuleMatch.HARDLINE)) {
                return best;
            }
            if (parts.get(i).separator().equals("|") && i + 1 < tokens.size() && !tokens.get(i + 1).isEmpty()) {
                String cmd = unwrap(tk).cmd();
                String next = unwrap(tokens.get(i + 1)).cmd();
                if (DOWNLOADERS.contains(cmd) && (SHELLS.contains(next) || INTERPRETERS.contains(next))) {
                    return hardline("pipe_to_shell", "下载内容直接交给解释器执行");
                }
            }
        }
        return best;
    }
}
