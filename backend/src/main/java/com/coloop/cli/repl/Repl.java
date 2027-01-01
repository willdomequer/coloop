package com.coloop.cli.repl;

import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Pattern;

import org.jline.terminal.Terminal;

import com.coloop.agent.event.RunEvent;
import com.coloop.agent.model.Checkpoint;
import com.coloop.agent.model.RunContext;
import com.coloop.agent.service.AgentLoop;
import com.coloop.cli.term.Ansi;
import com.coloop.common.ColoopHome;
import com.coloop.config.ColoopConfig;
import com.coloop.config.ConfigService;
import com.coloop.llm.model.ModelInfo;
import com.coloop.llm.provider.ModelRouter;
import com.coloop.llm.provider.ModelSpec;
import com.coloop.llm.provider.Provider;
import com.coloop.llm.provider.ProviderFactory;
import com.coloop.memory.model.MemoryEntry;
import com.coloop.memory.service.MemoryService;
import com.coloop.security.ApprovalRequest;
import com.coloop.security.PermissionPolicy;
import com.coloop.session.model.SessionEntity;
import com.coloop.session.service.SessionService;
import com.coloop.skill.model.Skill;
import com.coloop.skill.service.SkillService;
import com.coloop.common.Texts;
import com.coloop.tool.builtin.AgentTools;
import com.coloop.tool.core.AbortSignal;

/** {@code coloop chat}：基于进程内 Agent 循环的交互式 REPL。 */
public final class Repl {
    static final String HELP = """
            输入 / 弹出命令菜单（Tab 补全）

            /model                     打开模型选择器（↑↓ 选择，Enter 确认，Esc 取消）
            /model <编号|名称>          切换模型（同一 provider，如 /model hy4-flash 或 /model 2）
            /model <provider:model>    切换到其他 provider（如 /model openai:gpt-4o）
            /model <...> --default     切换并写入 ~/.coloop-java/coloop.toml 作为默认模型
            /permissions [模式]         查看/切换权限模式：read_only · ask · auto · full（加 --default 保存）
            /resume [会话ID前缀]        恢复历史会话（不带参数打开选择器）
            /compact [要求]             把较早的对话压缩成摘要，释放上下文（原始记录仍保存）
            /usage                     本会话 token 用量、上下文占用、压缩次数
            /memory                    查看长期记忆（USER.md / MEMORY.md / 每日笔记）及来源统计
            /memory forget <来源>       删除某一来源的全部记忆：untrusted · agent · owner
            /skills                    重新扫描并列出技能（新增技能从下一条消息起可用）
            /new                       开始新会话
            /help                      显示帮助
            /exit                      退出

            运行中按 Esc（或 Ctrl+C）中断当前任务，包括正在执行的命令；危险命令会弹出确认（允许本次 / 本会话允许同类 / 拒绝）。
            """;
    static final int MODEL_LIST_TIMEOUT_S = 8;
    static final Pattern COMMAND = Pattern.compile("^/[A-Za-z][\\w-]*$");

    private final AgentLoop loop;
    private final Path workspace;
    private final Function<String, Provider> providerFactory;
    private final Screen screen;
    private final Path historyFile;
    private final InputBox input;
    private final Map<String, List<ModelInfo>> modelCache = new HashMap<>();
    private String model;
    private String permissionMode;
    private RunContext rc;
    private List<String> modelChoices = List.of();
    private volatile EscWatcher esc;
    private volatile AbortSignal current;
    private boolean printedText;

    public Repl(AgentLoop loop, Path workspace, String model, Function<String, Provider> providerFactory, Screen screen) {
        this.loop = loop;
        this.workspace = workspace.toAbsolutePath().normalize();
        this.model = model;
        this.providerFactory = providerFactory != null ? providerFactory : ProviderFactory::create;
        this.screen = screen;
        this.permissionMode = PermissionPolicy.normalizeMode(loop.getConfig().getPermissions().getMode());
        this.historyFile = ColoopHome.ensure().resolve("history");
        if (loop.getApprovals() != null) {
            loop.getApprovals().setHandler(this::approve);
        }
        loop.setClarifyHandler(this::clarify);
        this.input = new InputBox(screen, historyFile, new SlashCompleter(SlashCompleter.COMMANDS, this::modelCompletions,
                PermissionPolicy.MODES));
    }

    private SessionService store() {
        return loop.getStore();
    }

    static boolean looksLikeCommand(String text) {
        return COMMAND.matcher(text.split("\\s+")[0]).matches(); // "/foo args" — not a path like "/tmp/x 是什么"
    }

    static String fmtCtx(int tokens) {
        if (tokens >= 1_000_000) {
            return tokens % 1_048_576 == 0 ? tokens / 1_048_576 + "M ctx" : String.format("%.1fM ctx", tokens / 1e6);
        }
        return tokens / 1000 + "K ctx";
    }

    static String ago(String iso) {
        try {
            OffsetDateTime then = OffsetDateTime.parse(iso);
            long secs = Duration.between(then, OffsetDateTime.now()).toSeconds();
            if (secs < 60) {
                return "刚刚";
            }
            if (secs < 3600) {
                return secs / 60 + " 分钟前";
            }
            if (secs < 86400) {
                return secs / 3600 + " 小时前";
            }
            return then.atZoneSameInstant(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("MM-dd HH:mm"));
        } catch (RuntimeException e) {
            return iso;
        }
    }

    private String modelLabel() {
        return model.contains(":") ? model.substring(model.indexOf(':') + 1) : model;
    }

    private String hint() {
        return modelLabel() + " · " + permissionMode + " · /help 帮助 · Esc 中断 · 连按 Ctrl+D 退出";
    }

    private RunContext newSession(String sessionId) {
        return RunContext.builder().sessionId(sessionId != null ? sessionId : Texts.newId()).workspace(workspace)
                .permissionMode(permissionMode).build();
    }

    // ------------------------------------------------------------------ 主循环
    public void run(String resumeId) {
        long started = System.nanoTime();
        rc = newSession(null);
        Banner.print(screen, ColoopHome.VERSION, modelLabel() + " · " + permissionMode + " · max "
                + loop.getConfig().getAgent().getMaxTurns() + " turns", workspace, historyFile);
        if (resumeId != null && store() != null) {
            resume(resumeId);
        }
        Terminal t = screen.terminal();
        Terminal.SignalHandler previous = t != null ? t.handle(Terminal.Signal.INT, s -> {
            AbortSignal a = current; // Ctrl+C 只中断正在进行的回复
            if (a != null) {
                a.set();
            }
        }) : null;
        Thread.ofVirtual().start(this::prefetchModels);
        try {
            loopForever();
        } finally {
            if (t != null && previous != null) {
                t.handle(Terminal.Signal.INT, previous);
            }
            printExitSummary((System.nanoTime() - started) / 1e9);
        }
    }

    private void loopForever() {
        while (true) {
            String text = input.read(hint());
            if (text == null) {
                return;
            }
            if (text.isEmpty()) {
                continue;
            }
            screen.println(Ansi.boldBlue("›") + " " + text);
            screen.println();
            String head = text.split("\\s+")[0];
            String arg = text.substring(head.length()).strip();
            switch (head) {
                case "/exit", "/quit" -> {
                    return;
                }
                case "/help" -> screen.print(HELP + "\n");
                case "/model" -> cmdModel(arg);
                case "/permissions" -> cmdPermissions(arg);
                case "/resume" -> cmdResume(arg);
                case "/compact" -> cmdCompact(arg);
                case "/usage" -> cmdUsage();
                case "/memory" -> cmdMemory(arg);
                case "/skills" -> cmdSkills();
                case "/new", "/reset" -> {
                    if (loop.getApprovals() != null) {
                        loop.getApprovals().resetSession(rc.getSessionId());
                    }
                    rc = newSession(null);
                    screen.println(Ansi.dim("new session"));
                    screen.println();
                }
                default -> {
                    if (looksLikeCommand(text)) {
                        screen.println(Ansi.yellow("未知命令 " + head) + "，输入 " + Ansi.bold("/") + " 查看可用命令\n");
                    } else {
                        runOne(text);
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ 一次运行
    void runOne(String text) {
        AbortSignal abort = new AbortSignal();
        current = abort;
        printedText = false;
        EscWatcher w = new EscWatcher(screen.terminal(), abort::set);
        esc = w;
        if (screen.interactive()) {
            w.start();
        }
        Map<String, String> names = new HashMap<>();
        try {
            loop.run(rc, text, abort, ev -> render(ev, names));
        } finally {
            w.stop();
            esc = null;
            current = null;
        }
    }

    private synchronized void newline() {
        if (printedText) {
            screen.println();
            printedText = false;
        }
    }

    synchronized void render(RunEvent ev, Map<String, String> names) {
        switch (ev) {
            case RunEvent.SubagentEvent s -> renderSubagent(s);
            case RunEvent.MessageDelta d -> {
                screen.print(d.text());
                printedText = true;
            }
            case RunEvent.ToolStarted s -> {
                newline();
                names.put(s.callId(), s.name());
                String args = "todo".equals(s.name()) ? "" : Ansi.fit(s.argsSummary(), 120);
                screen.println(Ansi.dim("⏺ " + s.name() + "  " + args));
            }
            case RunEvent.ToolFinished f when f.ok() && "todo".equals(names.get(f.callId())) -> {
                for (String line : AgentTools.renderTodos(rc.getTodos()).split("\n")) {
                    screen.println("  " + (line.startsWith("☑") || line.startsWith("(") ? Ansi.dim(line) : line));
                }
            }
            case RunEvent.ToolFinished f -> {
                String preview = Ansi.fit(f.resultPreview().replace('\n', ' '), 120);
                String line = "  ↳ " + (f.ok() ? "ok" : "failed") + " (" + f.durationMs() + "ms) " + preview;
                screen.println(f.ok() ? Ansi.dim(line) : Ansi.red(line));
            }
            case RunEvent.ContextCompacted c -> {
                newline();
                screen.println(Ansi.dim(String.format("⟳ 上下文已自动压缩：~%,d → ~%,d tokens", c.beforeTokens(), c.afterTokens())));
            }
            case RunEvent.SteerApplied s -> {
                newline();
                screen.println(Ansi.dim("↪ 已插入：" + s.text()));
            }
            case RunEvent.RunFinished f -> {
                if (!printedText && f.text() != null && !f.text().isEmpty()) {
                    screen.print(f.text());
                }
                screen.println();
                screen.println();
                Map<String, Object> u = f.usage();
                screen.println(Ansi.dim("  [" + u.getOrDefault("turns", 0) + " turns · in " + u.getOrDefault("input_tokens", 0)
                        + " · out " + u.getOrDefault("output_tokens", 0) + "]"));
                screen.println();
                printedText = false;
            }
            case RunEvent.RunAborted a -> {
                newline();
                screen.println(Ansi.dim("已中断当前回复") + "\n");
            }
            case RunEvent.RunFailed f -> {
                newline();
                screen.println(Ansi.red("run_failed: " + f.error()) + "\n");
            }
            default -> {
            }
        }
    }

    /** 以缩进树展示子任务进度：开始、工具调用、结果。 */
    private void renderSubagent(RunEvent.SubagentEvent ev) {
        RunEvent child = ev.event();
        Map<String, Object> meta = ev.meta();
        String pad = "  ".repeat(((Number) meta.getOrDefault("depth", 1)).intValue());
        String tag = "[" + (((Number) meta.getOrDefault("task_index", 0)).intValue() + 1) + "]";
        switch (child) {
            case RunEvent.RunStarted s -> {
                newline();
                screen.println(Ansi.dim(pad + "↳ 子任务 " + tag + " " + Ansi.fit(String.valueOf(meta.get("task")), 80)));
            }
            case RunEvent.ToolStarted s -> screen.println(Ansi.dim(pad + "  ⏺ " + s.name() + "  " + Ansi.fit(s.argsSummary(), 80)));
            case RunEvent.ToolFinished f when !f.ok() -> screen.println(Ansi.red(pad + "  ↳ failed " + Ansi.fit(f.resultPreview(), 80)));
            case RunEvent.RunFinished f -> screen.println(Ansi.dim(pad + "  ✓ " + tag + " "
                    + Ansi.fit(String.join(" ", f.text().trim().split("\\s+")), 100)));
            case RunEvent.RunFailed f -> screen.println(Ansi.red(pad + "  ✗ " + tag + " " + Ansi.fit(f.error(), 100)));
            case RunEvent.RunAborted a -> screen.println(Ansi.red(pad + "  ✗ " + tag + " " + a.reason()));
            case RunEvent.SubagentEvent s -> renderSubagent(s); // 孙任务事件：再缩进一层
            default -> {
            }
        }
    }

    // ------------------------------------------------------------------ 审批 / 澄清
    /** 就危险的工具调用询问用户（由审批服务调用，一次一个提示）。 */
    String approve(ApprovalRequest req) {
        synchronized (this) {
            newline();
            screen.println();
            screen.println(Ansi.bold(Ansi.yellow("⚠ 需要确认")) + " " + Ansi.dim("(" + req.tool() + ")"));
            if (req.command() != null && !req.command().isEmpty()) {
                screen.println("  " + Ansi.bold(req.command()));
            } else if (req.summary() != null && !req.summary().isEmpty()) {
                screen.println("  " + req.summary());
            }
            screen.println("  " + Ansi.dim("原因：" + req.reason()));
        }
        if (!screen.interactive()) {
            screen.println("  " + Ansi.red("✗ 非交互终端，已拒绝") + "\n");
            return ApprovalRequest.DENY;
        }
        List<Picker.Row> rows = List.of(new Picker.Row("允许本次"), new Picker.Row("本会话内允许同类操作", "规则：" + req.rule()),
                new Picker.Row("拒绝", "告诉模型换一种做法"));
        Integer idx = withTerminal(() -> Picker.pick(screen, "允许执行吗？", rows, 0));
        String answer = idx == null ? ApprovalRequest.DENY : switch (idx) {
            case 0 -> ApprovalRequest.ALLOW_ONCE;
            case 1 -> ApprovalRequest.ALLOW_SESSION;
            default -> ApprovalRequest.DENY;
        };
        screen.println("  " + switch (answer) {
            case ApprovalRequest.ALLOW_ONCE -> Ansi.green("✓ 已允许本次");
            case ApprovalRequest.ALLOW_SESSION -> Ansi.green("✓ 本会话内允许同类操作");
            default -> Ansi.red("✗ 已拒绝");
        });
        return answer;
    }

    /** 回答模型的 clarify() 提问；无人可答时返回 null。 */
    String clarify(String question, List<String> options) {
        synchronized (this) {
            newline();
            screen.println();
            screen.println(Ansi.boldBlue("? " + question));
        }
        if (!screen.interactive()) {
            screen.println("  " + Ansi.dim("（非交互终端，跳过）"));
            return null;
        }
        String answer = withTerminal(() -> {
            if (options == null || options.isEmpty()) {
                return input.ask("  › ");
            }
            List<Picker.Row> rows = new ArrayList<>(options.stream().map(Picker.Row::new).toList());
            rows.add(new Picker.Row("其他…", "自己输入"));
            Integer idx = Picker.pick(screen, "请选择", rows, 0);
            if (idx == null) {
                return null;
            }
            return idx < options.size() ? options.get(idx) : input.ask("  › ");
        });
        screen.println("  " + Ansi.dim(answer != null ? "→ " + answer : "（未回答）"));
        return answer;
    }

    /** 暂停 Esc 监听后再进行终端交互（否则按键会被它吞掉）。 */
    private <T> T withTerminal(java.util.function.Supplier<T> body) {
        EscWatcher w = esc;
        return w != null ? w.paused(body) : body.get();
    }

    // ------------------------------------------------------------------ /model
    private List<String[]> modelCompletions() {
        String provider = ModelSpec.parse(model).provider();
        List<ModelInfo> models = modelCache.getOrDefault(provider, ProviderFactory.knownModels(model));
        List<String[]> out = new ArrayList<>();
        for (ModelInfo m : models) {
            String meta = (provider + ":" + m.id()).equals(model) ? "当前"
                    : m.contextLength() != null && m.contextLength() > 0 ? fmtCtx(m.contextLength()) : "";
            out.add(new String[]{m.id(), meta});
        }
        return out;
    }

    private void prefetchModels() {
        try {
            List<ModelInfo> models = ProviderFactory.listModels(model, MODEL_LIST_TIMEOUT_S);
            if (!models.isEmpty()) {
                modelCache.put(ModelSpec.parse(model).provider(), models);
            }
        } catch (RuntimeException ignored) {
            // 尽力而为：补全回退到内置模型目录
        }
    }

    /** {@code spec} 所属 provider 的模型列表；获取失败时返回 null。 */
    private List<ModelInfo> fetchModels(String spec) {
        String provider = ModelSpec.parse(spec).provider();
        screen.print(Ansi.dim("正在获取模型列表…"));
        try {
            List<ModelInfo> models = CompletableFuture.supplyAsync(() -> ProviderFactory.listModels(spec, MODEL_LIST_TIMEOUT_S))
                    .get(MODEL_LIST_TIMEOUT_S + 2, TimeUnit.SECONDS);
            screen.print("\r\u001b[K");
            if (!models.isEmpty()) {
                modelCache.put(provider, models);
            }
            return models;
        } catch (Exception e) { // 列模型只是尽力而为，绝不能让 REPL 出错
            screen.print("\r\u001b[K");
            String reason = e instanceof java.util.concurrent.TimeoutException ? "超时"
                    : Ansi.fit(String.valueOf(e.getCause() != null ? e.getCause().getMessage() : e.getMessage()), 160);
            screen.println(Ansi.yellow("无法获取 " + provider + " 的模型列表：" + reason));
            return null;
        }
    }

    void cmdModel(String arg) {
        List<String> parts = new ArrayList<>(List.of(arg.isBlank() ? new String[0] : arg.split("\\s+")));
        boolean save = parts.removeIf(p -> p.equals("--default") || p.equals("-d"));
        if (parts.isEmpty()) {
            showModels();
            return;
        }
        String target = parts.getFirst();
        String spec;
        if (target.matches("\\d+")) {
            int idx = Integer.parseInt(target);
            if (modelChoices.isEmpty()) {
                screen.println(Ansi.yellow("先运行 /model 查看列表，再按编号切换") + "\n");
                return;
            }
            if (idx < 1 || idx > modelChoices.size()) {
                screen.println(Ansi.red("编号超出范围：1–" + modelChoices.size()) + "\n");
                return;
            }
            spec = modelChoices.get(idx - 1);
        } else {
            spec = ModelSpec.resolve(target, model);
        }
        switchAndReport(spec, save, true);
    }

    private void showModels() {
        String current = model;
        String provider = ModelSpec.parse(current).provider();
        if (!screen.interactive()) {
            screen.println("当前模型：" + Ansi.boldBlue(current));
        }
        List<ModelInfo> models = fetchModels(current);
        if (models == null) { // 接口不可达：回退到内置模型目录
            models = ProviderFactory.knownModels(current);
        }
        List<String> choices = new ArrayList<>(models.stream().map(m -> provider + ":" + m.id()).toList());
        List<String> fallback = loop.getConfig().getModel().getFallback();
        fallback.stream().filter(s -> !choices.contains(s)).forEach(choices::add);
        if (!choices.contains(current)) {
            choices.addFirst(current);
        }
        modelChoices = choices;
        Map<String, ModelInfo> info = new LinkedHashMap<>();
        models.forEach(m -> info.put(provider + ":" + m.id(), m));
        if (screen.interactive()) {
            List<Picker.Row> rows = new ArrayList<>();
            for (String spec : choices) {
                ModelInfo m = info.get(spec);
                List<String> tags = new ArrayList<>();
                if (spec.equals(current)) {
                    tags.add("当前");
                }
                if (m != null && m.contextLength() != null && m.contextLength() > 0) {
                    tags.add(fmtCtx(m.contextLength()));
                }
                if (fallback.contains(spec)) {
                    tags.add("fallback");
                }
                String meta = String.join(" · ", tags);
                if (m != null && m.description() != null && !m.description().isEmpty()) {
                    meta = meta.isEmpty() ? m.description() : meta + "  " + m.description();
                }
                rows.add(new Picker.Row(spec, meta));
            }
            Integer idx = Picker.pick(screen, "选择模型", rows, choices.indexOf(current));
            if (idx == null) {
                screen.println(Ansi.dim("已取消，保持当前模型") + "\n");
            } else if (choices.get(idx).equals(current)) {
                screen.println(Ansi.dim("仍使用 " + current) + "\n");
            } else {
                switchAndReport(choices.get(idx), false, false);
            }
            return;
        }
        screen.println();
        for (int i = 0; i < choices.size(); i++) {
            String spec = choices.get(i);
            ModelInfo m = info.get(spec);
            List<String> extra = new ArrayList<>();
            if (m != null && m.contextLength() != null && m.contextLength() > 0) {
                extra.add(fmtCtx(m.contextLength()));
            }
            if (fallback.contains(spec)) {
                extra.add("fallback");
            }
            String row = " " + (spec.equals(current) ? Ansi.boldBlue("●") : " ") + " " + (i + 1) + ". " + spec
                    + (extra.isEmpty() ? "" : Ansi.dim(" (" + String.join(", ", extra) + ")"))
                    + (m != null && m.description() != null && !m.description().isEmpty() ? "  " + Ansi.dim(m.description()) : "");
            screen.println(row);
        }
        screen.println();
        screen.println(Ansi.dim("用 /model <编号|名称|provider:model> 切换，加 --default 保存为默认") + "\n");
    }

    private void switchAndReport(String spec, boolean save, boolean validate) {
        List<ModelInfo> models = validate ? fetchModels(spec) : null;
        if (models != null && !models.isEmpty()) {
            String id = ModelSpec.parse(spec).model();
            if (models.stream().noneMatch(m -> m.id().equals(id))) {
                String avail = String.join(", ", models.stream().map(ModelInfo::id).sorted().toList());
                screen.println(Ansi.red(ModelSpec.parse(spec).provider() + " 没有模型 " + id + "，可选：" + avail) + "\n");
                return;
            }
        }
        try {
            switchModel(spec);
        } catch (RuntimeException e) {
            screen.println(Ansi.red("无法切换到 " + spec + "：" + e.getMessage()) + "\n");
            return;
        }
        screen.println("已切换到 " + Ansi.boldBlue(spec) + "（当前会话上下文保留）");
        if (save) {
            ColoopConfig cfg = ConfigService.load();
            cfg.getModel().setPrimary(spec);
            screen.println(Ansi.dim("已保存为默认模型：" + ConfigService.save(cfg)));
        }
        screen.println();
    }

    /** 原地替换主模型；保留备用模型与对话上下文。 */
    void switchModel(String spec) {
        Provider provider = providerFactory.apply(spec);
        ModelRouter old = loop.getRouter();
        loop.setRouter(new ModelRouter(Map.entry(spec, provider),
                old.getFallback().stream().filter(f -> !f.getKey().equals(spec)).toList(), old.getMaxRetries(),
                old.getBackoffBase()));
        loop.getConfig().getModel().setPrimary(spec);
        model = spec;
    }

    // ------------------------------------------------------------------ /permissions
    void cmdPermissions(String arg) {
        List<String> parts = new ArrayList<>(List.of(arg.isBlank() ? new String[0] : arg.split("\\s+")));
        boolean save = parts.removeIf(p -> p.equals("--default") || p.equals("-d"));
        List<String> modes = new ArrayList<>(PermissionPolicy.MODES.keySet());
        String mode;
        if (!parts.isEmpty()) {
            mode = parts.getFirst().toLowerCase().replace('-', '_');
            if (!PermissionPolicy.MODES.containsKey(mode)) {
                screen.println(Ansi.red("未知权限模式 " + parts.getFirst() + "，可选：" + String.join(", ", modes)) + "\n");
                return;
            }
        } else if (screen.interactive()) {
            List<Picker.Row> rows = modes.stream().map(m -> new Picker.Row(m,
                    (m.equals(permissionMode) ? "当前 · " : "") + PermissionPolicy.MODES.get(m))).toList();
            Integer idx = Picker.pick(screen, "选择权限模式", rows, modes.indexOf(permissionMode));
            if (idx == null) {
                screen.println(Ansi.dim("已取消") + "\n");
                return;
            }
            mode = modes.get(idx);
        } else {
            screen.println("当前权限模式：" + Ansi.boldBlue(permissionMode));
            for (String m : modes) {
                screen.println(" " + (m.equals(permissionMode) ? "●" : " ") + " " + String.format("%-10s", m) + " "
                        + Ansi.dim(PermissionPolicy.MODES.get(m)));
            }
            screen.println();
            return;
        }
        permissionMode = mode;
        rc.setPermissionMode(mode); // 从下一次运行起生效（每次运行开始时固定）
        loop.getConfig().getPermissions().setMode(mode);
        screen.println("权限模式：" + Ansi.boldBlue(mode) + " " + Ansi.dim(PermissionPolicy.MODES.get(mode)));
        if (save) {
            ColoopConfig cfg = ConfigService.load();
            cfg.getPermissions().setMode(mode);
            screen.println(Ansi.dim("已保存为默认：" + ConfigService.save(cfg)));
        }
        screen.println();
    }

    // ------------------------------------------------------------------ /resume
    void cmdResume(String arg) {
        if (store() == null) {
            screen.println(Ansi.yellow("会话存储未启用（[storage] enabled = false）") + "\n");
            return;
        }
        SessionEntity info;
        if (!arg.isBlank()) {
            info = store().find(arg.strip());
            if (info == null) {
                screen.println(Ansi.red("找不到会话 " + arg.strip() + "（或前缀不唯一）") + "\n");
                return;
            }
        } else {
            List<SessionEntity> sessions = store().listRecent(20, null).stream()
                    .filter(s -> !s.getId().equals(rc.getSessionId())).toList();
            if (sessions.isEmpty()) {
                screen.println(Ansi.dim("没有可恢复的历史会话") + "\n");
                return;
            }
            if (!screen.interactive()) {
                for (int i = 0; i < sessions.size(); i++) {
                    SessionEntity s = sessions.get(i);
                    screen.println(" " + (i + 1) + ". " + Texts.truncate(s.getId(), 8) + "  " + title(s) + "  "
                            + Ansi.dim(s.getMessageCount() + " 条 · " + ago(s.getUpdatedAt())));
                }
                screen.println(Ansi.dim("用 /resume <会话ID前缀> 恢复") + "\n");
                return;
            }
            List<Picker.Row> rows = sessions.stream().map(s -> new Picker.Row(title(s), sessionMeta(s))).toList();
            Integer idx = Picker.pick(screen, "恢复会话", rows, 0);
            if (idx == null) {
                screen.println(Ansi.dim("已取消") + "\n");
                return;
            }
            info = sessions.get(idx);
        }
        resume(info.getId());
    }

    private static String title(SessionEntity s) {
        return s.getTitle() == null || s.getTitle().isEmpty() ? "(无标题)" : s.getTitle();
    }

    private String sessionMeta(SessionEntity s) {
        List<String> parts = new ArrayList<>(List.of(s.getMessageCount() + " 条", ago(s.getUpdatedAt()), Texts.truncate(s.getId(), 8)));
        if (s.getWorkspace() != null && !Path.of(s.getWorkspace()).equals(workspace)) {
            parts.add(s.getWorkspace());
        }
        return String.join(" · ", parts);
    }

    void resume(String sessionId) {
        if (loop.getApprovals() != null && rc != null) {
            loop.getApprovals().resetSession(rc.getSessionId());
        }
        rc = AgentLoop.restore(store(), newSession(sessionId));
        SessionEntity info = store().get(sessionId);
        String name = info != null && info.getTitle() != null && !info.getTitle().isEmpty() ? info.getTitle()
                : Texts.truncate(sessionId, 8);
        screen.println("已恢复会话 " + Ansi.boldBlue(name) + " "
                + Ansi.dim("（" + rc.getHistory().size() + " 条消息" + (rc.getCheckpoint() != null ? "，含压缩摘要" : "") + "）"));
        List<Map<String, Object>> recap = rc.getHistory().stream()
                .filter(m -> ("user".equals(m.get("role")) || "assistant".equals(m.get("role")))
                        && m.get("content") instanceof String s && !s.isEmpty()).toList();
        for (Map<String, Object> m : recap.subList(Math.max(0, recap.size() - 4), recap.size())) {
            String text = String.join(" ", String.valueOf(m.get("content")).trim().split("\\s+"));
            text = text.length() <= 100 ? text : text.substring(0, 99) + "…";
            screen.println(Ansi.dim(("user".equals(m.get("role")) ? "›" : " ") + " " + text));
        }
        screen.println();
    }

    // ------------------------------------------------------------------ /compact /usage
    void cmdCompact(String guidance) {
        int before = loop.contextTokens(rc);
        screen.print(Ansi.dim("正在压缩上下文…"));
        Checkpoint cp;
        try {
            cp = loop.compact(rc, guidance.isBlank() ? null : guidance.strip(), null);
        } catch (RuntimeException e) {
            screen.print("\r\u001b[K");
            screen.println(Ansi.red("压缩失败：" + Ansi.fit(String.valueOf(e.getMessage()), 200)) + "\n");
            return;
        }
        screen.print("\r\u001b[K");
        if (cp == null) {
            screen.println(Ansi.dim("没有可压缩的内容（对话太短，或摘要未能缩小上下文）") + "\n");
            return;
        }
        screen.println(String.format("已压缩：上下文 ~%,d → ~%,d tokens，前 %d 条消息并入摘要（原始记录仍保存）%n", before,
                loop.contextTokens(rc), cp.covered()));
    }

    void cmdUsage() {
        Map<String, Long> t = rc.getTotals();
        int ctx = loop.contextTokens(rc);
        int win = loop.window(rc);
        double pct = win > 0 ? ctx * 100.0 / win : 0;
        double threshold = loop.getConfig().getContext().getCompactThreshold();
        Map<String, String> lines = new LinkedHashMap<>();
        lines.put("模型", model);
        lines.put("会话", Texts.truncate(rc.getSessionId(), 8) + (store() != null ? "" : "（未持久化）"));
        lines.put("权限模式", permissionMode);
        lines.put("运行 / 轮次", t.getOrDefault("runs", 0L) + " 次 / " + t.getOrDefault("turns", 0L) + " 轮");
        lines.put("输入 / 输出 tokens", String.format("%,d / %,d", t.getOrDefault("input_tokens", 0L), t.getOrDefault("output_tokens", 0L)));
        lines.put("上下文占用", String.format("~%,d / %,d tokens（%.1f%%，%.0f%% 时自动压缩）", ctx, win, pct, threshold * 100));
        lines.put("压缩次数", String.valueOf(t.getOrDefault("compactions", 0L)));
        lines.forEach((k, v) -> screen.println("  " + Ansi.dim(k) + " ".repeat(Math.max(1, 20 - Ansi.width(k))) + v));
        screen.println();
    }

    // ------------------------------------------------------------------ /memory /skills
    void cmdMemory(String arg) {
        MemoryService mem = loop.getMemory();
        if (mem == null) {
            screen.println(Ansi.yellow("记忆未启用（[memory] enabled = false）") + "\n");
            return;
        }
        String[] parts = arg.isBlank() ? new String[0] : arg.split("\\s+");
        if (parts.length > 0 && parts[0].equals("forget")) {
            String origin = parts.length > 1 ? parts[1] : "";
            if (!MemoryService.ORIGINS.contains(origin)) {
                screen.println(Ansi.red("用法：/memory forget <untrusted|agent|owner>") + "\n");
                return;
            }
            int n = mem.forget(origin);
            rc.setMemorySnapshot(null); // 下一轮即可看到清理后的记忆
            screen.println("已删除 " + n + " 条来源为 " + origin + " 的记忆\n");
            return;
        }
        screen.println(Ansi.dim("记忆目录：" + mem.getRoot()));
        Map<String, Map<String, Integer>> stats = mem.stats();
        if (stats.isEmpty()) {
            screen.println(Ansi.dim("还没有任何记忆。告诉我“记住……”即可保存。") + "\n");
            return;
        }
        Map<String, String> labels = Map.of("user", "USER.md 用户画像", "memory", "MEMORY.md 长期知识", "daily", "daily/ 每日笔记");
        for (String target : List.of("user", "memory")) {
            List<MemoryEntry> entries = mem.entries(target);
            if (entries.isEmpty()) {
                continue;
            }
            screen.println(Ansi.boldBlue(labels.get(target)));
            for (MemoryEntry e : entries) {
                String tag = switch (e.getOrigin()) {
                    case "agent" -> " " + Ansi.dim("· agent");
                    case "untrusted" -> " " + Ansi.yellow("· untrusted");
                    default -> "";
                };
                screen.println("  - " + e.getContent() + tag);
            }
        }
        if (stats.containsKey("daily")) {
            int n = stats.get("daily").values().stream().mapToInt(Integer::intValue).sum();
            screen.println(Ansi.boldBlue(labels.get("daily")) + " " + Ansi.dim(n + " 条（用 memory_search 检索）"));
        }
        Map<String, Integer> totals = new LinkedHashMap<>();
        for (String o : MemoryService.ORIGINS) {
            totals.put(o, stats.values().stream().mapToInt(s -> s.getOrDefault(o, 0)).sum());
        }
        screen.println(Ansi.dim("来源：owner " + totals.get("owner") + " · agent " + totals.get("agent") + " · untrusted "
                + totals.get("untrusted")) + "\n");
    }

    void cmdSkills() {
        SkillService reg = loop.getSkills();
        if (reg == null) {
            screen.println(Ansi.yellow("技能未启用（[skills] enabled = false）") + "\n");
            return;
        }
        reg.scan(new java.util.HashSet<>(loop.getRegistry().names()));
        rc.setSkillsSnapshot(null); // 从下一条消息起生效
        if (reg.getSkills().isEmpty()) {
            screen.println(Ansi.dim("没有技能。把含 SKILL.md 的目录放到 ~/.coloop-java/skills/ 或 <工作区>/.coloop/skills/") + "\n");
        }
        for (Skill s : reg.getSkills().values()) {
            String state = s.isAvailable() ? "" : " " + Ansi.yellow("(不可用：缺少工具 " + String.join(", ", s.getMissingTools()) + ")");
            screen.println("  " + Ansi.bold(s.getName()) + " " + Ansi.dim(s.getSource()) + state + "  " + s.getDescription());
        }
        for (Skill s : reg.getShadowed()) {
            screen.println("  " + Ansi.dim(s.getName() + " (" + s.getSource() + ") 被同名高优先级技能覆盖：" + s.getPath()));
        }
        for (String err : reg.getErrors()) {
            screen.println("  " + Ansi.red("加载失败：" + err));
        }
        screen.println();
    }

    // ------------------------------------------------------------------ 退出
    void printExitSummary(double wallSeconds) {
        String savedId = null;
        boolean canContinue = false;
        if (store() != null) {
            try {
                SessionEntity info = store().get(rc.getSessionId());
                savedId = info != null && info.getMessageCount() > 0 ? info.getId() : null;
                canContinue = store().latest(workspace) != null;
            } catch (RuntimeException ignored) {
                // 汇总中不显示恢复提示
            }
        }
        screen.println();
        screen.print(ExitSummary.build(loop.getMeter(), wallSeconds, savedId, canContinue, workspace));
    }
}
