package com.coloop.security;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.coloop.tool.core.Capability;
import com.coloop.tool.core.ToolSpec;

/** (tool capability, arguments, permission mode) → ALLOW / DENY / ASK. */
public final class PermissionPolicy {
    public static final Map<String, String> MODES = new LinkedHashMap<>();
    public static final String DEFAULT_MODE = "auto";
    /** strictness order used for sub-agents (a child is never looser than its parent) */
    public static final List<String> MODE_ORDER = List.of("read_only", "ask", "auto", "full");

    static {
        MODES.put("read_only", "只读：禁止写文件和执行命令");
        MODES.put("ask", "询问：每条命令都需确认");
        MODES.put("auto", "自动：普通命令直接执行，危险命令需确认（默认）");
        MODES.put("full", "完全：除硬红线外全部放行");
    }

    public enum Verdict { ALLOW, DENY, ASK }

    public record Decision(Verdict verdict, String rule, String reason) {
    }

    private PermissionPolicy() {
    }

    public static String normalizeMode(String mode) {
        String m = (mode == null || mode.isBlank() ? DEFAULT_MODE : mode).strip().toLowerCase().replace('-', '_');
        return MODES.containsKey(m) ? m : DEFAULT_MODE;
    }

    public static boolean isMode(String mode) {
        return mode != null && MODES.containsKey(mode.strip().toLowerCase().replace('-', '_'));
    }

    public static String stricter(String a, String b) {
        int ia = MODE_ORDER.indexOf(a);
        int ib = MODE_ORDER.indexOf(b);
        return MODE_ORDER.get(Math.min(ia < 0 ? 1 : ia, ib < 0 ? 1 : ib));
    }

    /** The shell command an exec-capability tool is about to run (for rules and display). */
    public static String commandOf(ToolSpec spec, Map<String, Object> args) {
        if (spec.getCapability() != Capability.EXEC) {
            return null;
        }
        return args.get("command") instanceof String s ? s : null;
    }

    static boolean allowlisted(String command, List<String> allow) {
        String c = command.strip();
        return allow.stream().map(String::strip).filter(a -> !a.isEmpty())
                .anyMatch(a -> c.equals(a) || c.startsWith(a + " "));
    }

    public static Decision decide(ToolSpec spec, Map<String, Object> args, String mode, Path workspace, List<String> allow) {
        mode = normalizeMode(mode);
        Capability cap = spec.getCapability();
        if (cap == Capability.EXEC) {
            String command = commandOf(spec, args);
            command = command == null ? "" : command;
            RuleMatch m = CommandRules.analyze(command, workspace);
            if (m.verdict().equals(RuleMatch.HARDLINE)) {
                return new Decision(Verdict.DENY, m.rule(), "硬红线：" + m.reason());
            }
            if (mode.equals("read_only")) {
                return new Decision(Verdict.DENY, "read_only", "只读模式禁止执行命令");
            }
            if (mode.equals("full")) {
                return new Decision(Verdict.ALLOW, m.rule(), m.reason());
            }
            if (allow != null && !allow.isEmpty() && allowlisted(command, allow)) {
                return new Decision(Verdict.ALLOW, "allowlist", "命中配置的放行列表");
            }
            boolean danger = m.verdict().equals(RuleMatch.DANGER);
            if (mode.equals("ask")) {
                return new Decision(Verdict.ASK, danger ? m.rule() : "ask_mode", danger ? m.reason() : "询问模式：执行命令需确认");
            }
            return danger ? new Decision(Verdict.ASK, m.rule(), m.reason()) : new Decision(Verdict.ALLOW, m.rule(), m.reason());
        }
        if (cap == Capability.WRITE) {
            return mode.equals("read_only") ? new Decision(Verdict.DENY, "read_only", "只读模式禁止写文件")
                    : new Decision(Verdict.ALLOW, "workspace_write", "工作区内写入");
        }
        if (cap == Capability.EXTERNAL) {
            if (mode.equals("read_only")) {
                return new Decision(Verdict.DENY, "read_only", "只读模式禁止外部副作用");
            }
            if (mode.equals("full")) {
                return new Decision(Verdict.ALLOW, "external", "完全模式");
            }
            return new Decision(Verdict.ASK, "external", spec.getName() + " 会产生外部副作用");
        }
        return new Decision(Verdict.ALLOW, cap.wire(), "只读/网络工具");
    }
}
