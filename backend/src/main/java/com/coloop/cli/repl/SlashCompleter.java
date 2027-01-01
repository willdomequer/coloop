package com.coloop.cli.repl;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import org.jline.reader.Candidate;
import org.jline.reader.Completer;
import org.jline.reader.LineReader;
import org.jline.reader.ParsedLine;

/** {@code /} → 命令菜单；{@code /model <前缀>} → 模型 id；{@code /permissions <前缀>} → 权限模式。 */
final class SlashCompleter implements Completer {
    /** 斜杠命令 → 菜单中显示的简短说明 */
    static final Map<String, String> COMMANDS = new LinkedHashMap<>();

    static {
        COMMANDS.put("/model", "查看或切换模型");
        COMMANDS.put("/permissions", "查看或切换权限模式");
        COMMANDS.put("/resume", "恢复历史会话");
        COMMANDS.put("/compact", "压缩上下文（可附加要求）");
        COMMANDS.put("/usage", "本会话用量与上下文占用");
        COMMANDS.put("/memory", "查看长期记忆（forget <来源> 清理）");
        COMMANDS.put("/skills", "列出技能并重新扫描");
        COMMANDS.put("/new", "开始新会话");
        COMMANDS.put("/help", "显示帮助");
        COMMANDS.put("/exit", "退出");
    }

    private final Map<String, String> commands;
    /** [(模型 id, 附加说明)] */
    private final Supplier<List<String[]>> models;
    private final Map<String, String> modes;

    SlashCompleter(Map<String, String> commands, Supplier<List<String[]>> models, Map<String, String> modes) {
        this.commands = commands;
        this.models = models;
        this.modes = modes;
    }

    Map<String, String> commands() {
        return commands;
    }

    /** {@code /mo args} → {@code /model args}：前缀取第一个匹配的命令。 */
    String resolve(String text) {
        if (!text.startsWith("/")) {
            return text;
        }
        int sp = text.indexOf(' ');
        String head = sp < 0 ? text : text.substring(0, sp);
        if (commands.containsKey(head)) {
            return text;
        }
        for (String c : commands.keySet()) {
            if (c.startsWith(head)) {
                return c + (sp < 0 ? "" : text.substring(sp));
            }
        }
        return text;
    }

    @Override
    public void complete(LineReader reader, ParsedLine line, List<Candidate> out) {
        String buf = line.line().substring(0, Math.min(line.cursor(), line.line().length()));
        if (!buf.startsWith("/")) {
            return;
        }
        if (line.wordIndex() == 0) {
            commands.forEach((name, desc) -> out.add(new Candidate(name, name, null, desc, " ", null, true)));
            return;
        }
        if (line.wordIndex() != 1) {
            return;
        }
        String cmd = line.words().getFirst();
        if ("/model".equals(cmd)) {
            for (String[] m : models.get()) {
                out.add(new Candidate(m[0], m[0], null, m[1].isEmpty() ? null : m[1], null, null, true));
            }
        } else if ("/permissions".equals(cmd) && modes != null) {
            modes.forEach((mode, desc) -> out.add(new Candidate(mode, mode, null, desc, null, null, true)));
        }
    }
}
