package com.coloop.cli.repl;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import com.coloop.cli.term.Ansi;
import com.coloop.common.ColoopHome;
import com.coloop.common.Texts;
import com.coloop.gateway.client.GatewayClient;

/**
 * {@code coloop chat --remote}：同一套终端界面，但通过 Gateway 的 WebSocket 驱动。
 * 会话、运行、审批与存储都在 Gateway 上；本客户端只发送 {@code chat.send} 并渲染事件流。
 * 审批 / 澄清以事件形式到达，用 {@code approval.respond} / {@code clarify.respond} 作答（任一客户端先答先得）。
 */
public final class RemoteRepl {
    static final Map<String, String> COMMANDS = new LinkedHashMap<>();
    static final String HELP = """
            远程模式：会话、运行与审批都在 Gateway 上，多个客户端可同时连接同一会话。

            /model [名称]          切换 Gateway 的主模型
            /permissions [模式]    切换本会话权限模式（下一次运行生效）
            /resume [ID前缀]       打开 Gateway 上的历史会话
            /compact [要求]        压缩当前会话上下文
            /usage                 用量与上下文占用
            /new                   新会话
            /exit                  断开（Gateway 与正在运行的任务不受影响）

            运行中按 Esc 中断当前任务。
            """;
    static final Map<String, String> APPROVAL_LABELS = Map.of("allow_once", "允许本次", "allow_session", "本会话内允许同类操作",
            "deny", "拒绝");

    static {
        for (String c : List.of("/model", "/permissions", "/resume", "/compact", "/usage", "/new", "/help", "/exit")) {
            COMMANDS.put(c, SlashCompleter.COMMANDS.get(c));
        }
    }

    private final GatewayClient client;
    private final Screen screen;
    private final Map<String, Object> hello;
    private final Path historyFile;
    private final InputBox input;
    private final LinkedBlockingQueue<Map<String, Object>> prompts = new LinkedBlockingQueue<>();
    private volatile List<String[]> models = List.of();
    private volatile String sessionKey;
    private volatile String model;
    private volatile String mode;
    private volatile String runId;
    private volatile CountDownLatch runDone;
    private volatile EscWatcher esc;
    private boolean printed;

    public RemoteRepl(GatewayClient client, String sessionKey, Screen screen) {
        this.client = client;
        this.screen = screen;
        this.sessionKey = sessionKey;
        this.hello = client.getHello();
        this.model = String.valueOf(hello.getOrDefault("model", ""));
        this.mode = String.valueOf(hello.getOrDefault("permissionMode", ""));
        this.historyFile = ColoopHome.ensure().resolve("history");
        this.input = new InputBox(screen, historyFile, new SlashCompleter(COMMANDS, () -> models, null));
        client.onEvent(this::onEvent);
    }

    // ------------------------------------------------------------------ 事件
    private boolean mine(Map<String, Object> p) {
        return sessionKey != null && sessionKey.equals(p.get("sessionKey"));
    }

    @SuppressWarnings("unchecked")
    void onEvent(Map<String, Object> frame) {
        Object ev = frame.get("event");
        Map<String, Object> p = frame.get("payload") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        if ("agent".equals(ev) && mine(p)) {
            renderAgent(p);
        } else if (("approval".equals(ev) || "clarify".equals(ev)) && mine(p) && "request".equals(p.get("phase"))) {
            Map<String, Object> req = new LinkedHashMap<>(p);
            req.put("kind", ev);
            prompts.add(req);
        } else if ("compaction".equals(ev) && mine(p)) {
            newline();
            screen.println(Ansi.dim(String.format("⟳ 上下文已压缩：~%,d → ~%,d tokens", num(p.get("beforeTokens")),
                    num(p.get("afterTokens")))));
        } else if ("gateway".equals(ev) && "config".equals(p.get("phase"))) {
            if (p.get("config") instanceof Map<?, ?> cfg && cfg.get("model") instanceof Map<?, ?> mm && mm.get("primary") != null) {
                model = String.valueOf(mm.get("primary"));
            }
        } else if ("gateway".equals(ev) && List.of("draining", "stop").contains(p.get("phase"))) {
            screen.println("\n" + Ansi.yellow("Gateway " + p.get("phase")));
        }
    }

    private static long num(Object o) {
        return o instanceof Number n ? n.longValue() : 0;
    }

    private synchronized void newline() {
        if (printed) {
            screen.println();
            printed = false;
        }
    }

    @SuppressWarnings("unchecked")
    private synchronized void renderAgent(Map<String, Object> p) {
        Object stream = p.get("stream");
        Object phase = p.get("phase");
        if ("assistant".equals(stream)) {
            screen.print(String.valueOf(p.getOrDefault("delta", "")));
            printed = true;
        } else if ("tool".equals(stream) && "start".equals(phase)) {
            newline();
            screen.println(Ansi.dim("⏺ " + p.getOrDefault("name", "") + "  " + Ansi.fit(String.valueOf(p.getOrDefault("args", "")), 120)));
        } else if ("tool".equals(stream) && "end".equals(phase)) {
            boolean ok = Boolean.TRUE.equals(p.get("ok"));
            String line = "  ↳ " + (ok ? "ok" : "failed") + " (" + p.getOrDefault("durationMs", 0) + "ms) "
                    + Ansi.fit(String.valueOf(p.getOrDefault("preview", "")).replace('\n', ' '), 120);
            screen.println(ok ? Ansi.dim(line) : Ansi.red(line));
        } else if ("steer".equals(stream)) {
            newline();
            screen.println(Ansi.dim("↪ 已插入：" + p.getOrDefault("text", "")));
        } else if ("lifecycle".equals(stream) && "start".equals(phase)) {
            runId = String.valueOf(p.get("runId"));
        } else if ("lifecycle".equals(stream) && List.of("end", "error", "aborted").contains(phase)) {
            if ("end".equals(phase)) {
                Object text = p.get("text");
                if (!printed && text != null && !String.valueOf(text).isEmpty()) {
                    screen.print(String.valueOf(text));
                    printed = true;
                }
                newline();
                Map<String, Object> u = p.get("usage") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
                screen.println("\n" + Ansi.dim("  [" + u.getOrDefault("turns", 0) + " turns · in " + u.getOrDefault("input_tokens", 0)
                        + " · out " + u.getOrDefault("output_tokens", 0) + "]") + "\n");
            } else if ("error".equals(phase)) {
                newline();
                screen.println(Ansi.red("run_failed: " + p.getOrDefault("error", "")) + "\n");
            } else {
                newline();
                screen.println(Ansi.dim("已中断当前回复") + "\n");
            }
            CountDownLatch done = runDone;
            if (done != null && String.valueOf(p.get("runId")).equals(runId)) {
                done.countDown();
            }
        }
    }

    // ------------------------------------------------------------------ 审批 / 澄清
    private void answer(Map<String, Object> req) {
        try {
            if ("approval".equals(req.get("kind"))) {
                approve(req);
            } else {
                clarify(req);
            }
        } catch (Exception e) { // 别的客户端先答了，或已过期
            screen.println("  " + Ansi.dim(String.valueOf(e.getMessage())));
        }
    }

    @SuppressWarnings("unchecked")
    private void approve(Map<String, Object> p) throws Exception {
        newline();
        screen.println("\n" + Ansi.bold(Ansi.yellow("⚠ 需要确认")) + " " + Ansi.dim("(" + p.getOrDefault("tool", "") + ")"));
        Object what = p.get("command") != null ? p.get("command") : p.getOrDefault("summary", "");
        screen.println("  " + Ansi.bold(String.valueOf(what)));
        screen.println("  " + Ansi.dim("原因：" + p.getOrDefault("reason", "")));
        List<String> options = p.get("options") instanceof List<?> l && !l.isEmpty() ? (List<String>) l : List.of("deny");
        String choice = "deny";
        if (screen.interactive()) {
            List<Picker.Row> rows = options.stream().map(o -> new Picker.Row(APPROVAL_LABELS.getOrDefault(o, o))).toList();
            Integer idx = withTerminal(() -> Picker.pick(screen, "允许执行吗？", rows, 0));
            choice = idx != null ? options.get(idx) : "deny";
        }
        client.request("approval.respond", Map.of("approvalId", p.get("approvalId"), "choice", choice));
        screen.println("  " + ("deny".equals(choice) ? Ansi.red("✗ 已拒绝") : Ansi.green("✓ " + APPROVAL_LABELS.getOrDefault(choice, choice))));
    }

    @SuppressWarnings("unchecked")
    private void clarify(Map<String, Object> p) throws Exception {
        newline();
        screen.println("\n" + Ansi.boldBlue("? " + p.getOrDefault("question", "")));
        List<String> options = p.get("options") instanceof List<?> l ? (List<String>) l : List.of();
        String answer = null;
        if (screen.interactive()) {
            answer = withTerminal(() -> {
                if (options.isEmpty()) {
                    return input.ask("  › ");
                }
                Integer idx = Picker.pick(screen, "请选择", options.stream().map(Picker.Row::new).toList(), 0);
                return idx != null ? options.get(idx) : null;
            });
        }
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("clarifyId", p.get("clarifyId"));
        params.put("answer", answer);
        client.request("clarify.respond", params);
        screen.println("  " + Ansi.dim("→ " + (answer != null ? answer : "（未回答）")));
    }

    private <T> T withTerminal(java.util.function.Supplier<T> body) {
        EscWatcher w = esc;
        return w != null ? w.paused(body) : body.get();
    }

    // ------------------------------------------------------------------ 命令
    private String ensureSession() throws Exception {
        if (sessionKey == null) {
            sessionKey = String.valueOf(client.request("sessions.create", Map.of()).get("sessionKey"));
        }
        return sessionKey;
    }

    /** 发送一条消息并等到这次运行结束；等待期间处理审批 / 澄清提示。 */
    void send(String text) throws Exception {
        String key = ensureSession();
        CountDownLatch done = new CountDownLatch(1);
        runDone = done;
        printed = false;
        Map<String, Object> r = client.request("chat.send", Map.of("sessionKey", key, "text", text, "mode", "followup"));
        runId = String.valueOf(r.get("runId"));
        EscWatcher w = new EscWatcher(screen.terminal(), () -> Thread.ofVirtual().start(() -> {
            try {
                client.request("chat.abort", Map.of("sessionKey", key));
            } catch (Exception ignored) {
                // 运行可能刚好结束
            }
        }));
        esc = w;
        if (screen.interactive()) {
            w.start();
        }
        try {
            while (!done.await(100, TimeUnit.MILLISECONDS)) {
                if (client.isClosed()) {
                    screen.println("\n" + Ansi.red("与 Gateway 的连接已断开"));
                    return;
                }
                Map<String, Object> req = prompts.poll();
                if (req != null) {
                    answer(req);
                }
            }
        } finally {
            w.stop();
            esc = null;
            runDone = null;
        }
    }

    @SuppressWarnings("unchecked")
    void resume(String arg) throws Exception {
        String key;
        if (!arg.isBlank()) {
            key = arg.strip();
        } else {
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Object o : (List<Object>) client.request("sessions.list", Map.of("limit", 20)).get("sessions")) {
                Map<String, Object> s = (Map<String, Object>) o;
                if (!String.valueOf(s.get("sessionKey")).equals(sessionKey) && num(s.get("messages")) > 0) {
                    rows.add(s);
                }
            }
            if (rows.isEmpty()) {
                screen.println(Ansi.dim("Gateway 上没有其他会话") + "\n");
                return;
            }
            if (!screen.interactive()) {
                rows.forEach(s -> screen.println(" " + Texts.truncate(String.valueOf(s.get("sessionKey")), 8) + "  " + title(s)));
                return;
            }
            Integer idx = Picker.pick(screen, "恢复会话", rows.stream().map(s -> new Picker.Row(title(s), s.get("messages") + " 条 · "
                    + Texts.truncate(String.valueOf(s.get("sessionKey")), 8) + " · " + s.get("status"))).toList(), 0);
            if (idx == null) {
                return;
            }
            key = String.valueOf(rows.get(idx).get("sessionKey"));
        }
        Map<String, Object> h = client.request("chat.history", Map.of("sessionKey", key));
        sessionKey = String.valueOf(h.get("sessionKey"));
        List<Map<String, Object>> items = (List<Map<String, Object>>) h.getOrDefault("items", List.of());
        String name = h.get("title") != null && !String.valueOf(h.get("title")).isEmpty() ? String.valueOf(h.get("title"))
                : Texts.truncate(key, 8);
        screen.println("已打开会话 " + Ansi.boldBlue(name) + " " + Ansi.dim("（" + items.size() + " 项 · " + h.get("status") + "）"));
        List<Map<String, Object>> chat = items.stream().filter(i -> "user".equals(i.get("role")) || "assistant".equals(i.get("role"))).toList();
        for (Map<String, Object> it : chat.subList(Math.max(0, chat.size() - 4), chat.size())) {
            String text = String.join(" ", String.valueOf(it.get("text")).trim().split("\\s+"));
            screen.println(Ansi.dim(("user".equals(it.get("role")) ? "›" : " ") + " " + Ansi.fit(text, 100)));
        }
        screen.println();
    }

    private static String title(Map<String, Object> s) {
        Object t = s.get("title");
        return t == null || String.valueOf(t).isEmpty() ? "(无标题)" : String.valueOf(t);
    }

    /** 处理斜杠命令；返回 false 表示退出。 */
    @SuppressWarnings("unchecked")
    boolean command(String text) throws Exception {
        String cmd = text.split("\\s+")[0];
        String arg = text.substring(cmd.length()).strip();
        switch (cmd) {
            case "/exit", "/quit" -> {
                return false;
            }
            case "/help" -> screen.print(HELP + "\n");
            case "/new" -> {
                sessionKey = null;
                screen.println(Ansi.dim("new session") + "\n");
            }
            case "/resume" -> resume(arg);
            case "/model" -> {
                if (arg.isEmpty()) {
                    List<Map<String, Object>> list = (List<Map<String, Object>>) client.request("models.list", Map.of()).get("models");
                    models = list.stream().map(m -> new String[]{String.valueOf(m.get("id")),
                            Boolean.TRUE.equals(m.get("current")) ? "当前" : ""}).toList();
                    if (!screen.interactive()) {
                        list.forEach(m -> screen.println(" " + (Boolean.TRUE.equals(m.get("current")) ? "●" : " ") + " " + m.get("spec")));
                        return true;
                    }
                    int cur = 0;
                    for (int i = 0; i < list.size(); i++) {
                        if (Boolean.TRUE.equals(list.get(i).get("current"))) {
                            cur = i;
                        }
                    }
                    Integer idx = Picker.pick(screen, "选择模型", list.stream().map(m -> new Picker.Row(String.valueOf(m.get("spec")),
                            Ansi.fit(String.valueOf(m.getOrDefault("description", "")), 60))).toList(), cur);
                    if (idx == null) {
                        return true;
                    }
                    arg = String.valueOf(list.get(idx).get("spec"));
                }
                Map<String, Object> cfg = client.request("config.set", Map.of("key", "model.primary", "value", arg));
                model = String.valueOf(((Map<String, Object>) cfg.get("model")).get("primary"));
                screen.println("Gateway 主模型：" + Ansi.boldBlue(model) + "\n");
            }
            case "/permissions" -> {
                if (arg.isEmpty()) {
                    screen.println("当前权限模式：" + mode + "（用 /permissions <read_only|ask|auto|full> 切换）\n");
                    return true;
                }
                Map<String, Object> params = new LinkedHashMap<>(Map.of("key", "permissions.mode", "value", arg));
                if (sessionKey != null) {
                    params.put("sessionKey", sessionKey);
                }
                client.request("config.set", params);
                mode = arg.replace('-', '_');
                screen.println("权限模式：" + Ansi.boldBlue(mode) + "（下一次运行生效）\n");
            }
            case "/compact" -> {
                if (sessionKey == null) {
                    screen.println(Ansi.dim("当前会话为空") + "\n");
                    return true;
                }
                Map<String, Object> params = new LinkedHashMap<>();
                params.put("sessionKey", sessionKey);
                params.put("guidance", arg.isEmpty() ? null : arg);
                Map<String, Object> r = client.request("sessions.compact", params, 300);
                screen.println((Boolean.TRUE.equals(r.get("compacted"))
                        ? String.format("已压缩：~%,d → ~%,d tokens", num(r.get("beforeTokens")), num(r.get("afterTokens")))
                        : "没有可压缩的内容") + "\n");
            }
            case "/usage" -> {
                if (sessionKey == null) {
                    screen.println(Ansi.dim("当前会话为空") + "\n");
                    return true;
                }
                Map<String, Object> h = client.request("chat.history", Map.of("sessionKey", sessionKey));
                Map<String, Object> u = (Map<String, Object>) h.getOrDefault("usage", Map.of());
                screen.println(String.format("  会话 %s · %d 次运行 · in %,d · out %,d · 上下文 ~%,d/%,d%n", Texts.truncate(sessionKey, 8),
                        num(u.get("runs")), num(u.get("input_tokens")), num(u.get("output_tokens")), num(h.get("contextTokens")),
                        num(h.get("window"))));
            }
            default -> screen.println(Ansi.yellow("未知命令 " + cmd) + "，远程模式可用：" + String.join(" ", COMMANDS.keySet()) + "\n");
        }
        return true;
    }

    // ------------------------------------------------------------------ 主循环
    public void run() {
        long started = System.nanoTime();
        Banner.print(screen, ColoopHome.VERSION, model + " · remote", Path.of(String.valueOf(hello.getOrDefault("workspace", "."))),
                historyFile);
        screen.println(Ansi.dim("已连接 Gateway " + client.getUrl() + "（protocol " + hello.get("protocol") + "）") + "\n");
        try {
            if (sessionKey != null) {
                resume(sessionKey);
            }
            while (!client.isClosed()) {
                String text = input.read(model + " · remote · " + mode + " · /help 帮助 · Esc 中断 · 连按 Ctrl+D 退出");
                if (text == null) {
                    break;
                }
                if (text.isEmpty()) {
                    continue;
                }
                screen.println(Ansi.boldBlue("›") + " " + text + "\n");
                try {
                    if (Repl.looksLikeCommand(text)) {
                        if (!command(text)) {
                            break;
                        }
                    } else {
                        send(text);
                    }
                } catch (GatewayClient.RpcException e) {
                    screen.println(Ansi.red(e.getMessage()) + "\n");
                }
            }
        } catch (Exception e) {
            screen.println(Ansi.red(String.valueOf(e.getMessage())));
        } finally {
            screen.println("\n" + Ansi.dim(String.format("Disconnected after %.1fs.", (System.nanoTime() - started) / 1e9)));
            if (sessionKey != null) {
                screen.println("To reopen this session: coloop chat --remote --resume=" + sessionKey);
            }
        }
    }
}
