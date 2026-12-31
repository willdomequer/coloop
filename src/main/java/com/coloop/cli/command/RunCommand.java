package com.coloop.cli.command;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.Callable;

import com.coloop.agent.event.RunEvent;
import com.coloop.agent.model.RunContext;
import com.coloop.agent.service.AgentLoop;
import com.coloop.app.AgentRuntime;
import com.coloop.cli.CliSupport;
import com.coloop.cli.term.Ansi;
import com.coloop.common.Json;
import com.coloop.common.Texts;
import com.coloop.config.ColoopConfig;
import com.coloop.security.ApprovalRequest;
import com.coloop.security.PermissionPolicy;

import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

/** {@code coloop run}：执行一个任务并打印结果；危险命令默认拒绝，除非 --yes。 */
@Command(name = "run", description = "Run one task and print the result. Risky commands are denied unless --yes.")
public class RunCommand implements Callable<Integer> {
    @Parameters(index = "0", description = "the task or message for the agent")
    String prompt;
    @Option(names = {"-w", "--workspace"}, description = "working directory")
    Path workspace = Path.of(".");
    @Option(names = {"-m", "--model"}, description = "override primary model")
    String model;
    @Option(names = "--json", description = "emit events as JSON lines")
    boolean json;
    @Option(names = {"-y", "--yes"}, description = "auto-approve risky commands (hardline still refused)")
    boolean yes;
    @Option(names = {"-p", "--permission-mode"}, description = "read_only | ask | auto | full")
    String permissionMode;
    @Option(names = {"-s", "--session"}, description = "continue a session by id (prefix ok)")
    String session;
    @Option(names = {"-c", "--continue"}, description = "continue the latest session in this workspace")
    boolean cont;

    @Override
    public Integer call() {
        Path ws = workspace.toAbsolutePath().normalize();
        String mode = CliSupport.checkMode(permissionMode);
        try (CliSupport.Services s = CliSupport.open()) {
            ColoopConfig cfg = s.config();
            mode = mode != null ? mode : PermissionPolicy.normalizeMode(cfg.getPermissions().getMode());
            String sid = CliSupport.resolveSession(s.sessions(), session, cont, ws);
            AgentLoop loop = AgentRuntime.builder().config(cfg).workspace(ws).model(model).sessions(s.sessions())
                    .audit(s.audit()).cron(s.cron()).approvalHandler(yes ? r -> ApprovalRequest.ALLOW_ONCE : null).build().getLoop();
            RunContext rc = RunContext.builder().sessionId(sid != null ? sid : Texts.newId()).workspace(ws).permissionMode(mode).build();
            if (sid != null && s.sessions() != null) {
                AgentLoop.restore(s.sessions(), rc);
            }
            Printer p = new Printer(json);
            loop.run(rc, prompt, null, p::accept);
            return p.code();
        }
    }

    /** 把事件流打印到终端（或 --json 时逐行输出 JSON）。 */
    static final class Printer {
        private final boolean json;
        private boolean printed;
        private boolean hinted;
        private String finalText = "";
        private int failed;

        Printer(boolean json) {
            this.json = json;
        }

        int code() {
            return failed != 0 ? failed : finalText.isEmpty() ? 1 : 0;
        }

        synchronized void accept(RunEvent ev) {
            if (ev instanceof RunEvent.SubagentEvent s && !json) {
                Map<String, Object> meta = s.meta();
                String pad = "  ".repeat(((Number) meta.getOrDefault("depth", 1)).intValue());
                if (s.event() instanceof RunEvent.RunStarted) {
                    System.out.println(Ansi.dim(pad + "↳ sub-task " + (((Number) meta.getOrDefault("task_index", 0)).intValue() + 1)
                            + ": " + Ansi.fit(String.valueOf(meta.get("task")), 80)));
                } else if (s.event() instanceof RunEvent.ToolStarted t) {
                    System.out.println(Ansi.dim(pad + "  ⏺ " + t.name() + "  " + Ansi.fit(t.argsSummary(), 80)));
                }
                return;
            }
            if (json) {
                System.out.println(Json.write(CliSupport.eventMap(ev)));
                if (ev instanceof RunEvent.RunFinished f) {
                    finalText = f.text();
                } else if (ev instanceof RunEvent.RunFailed || ev instanceof RunEvent.RunAborted) {
                    failed = 1;
                }
                return;
            }
            switch (ev) {
                case RunEvent.MessageDelta d -> {
                    System.out.print(d.text());
                    System.out.flush();
                    printed = true;
                }
                case RunEvent.ToolStarted t -> {
                    if (printed) {
                        System.out.println();
                        printed = false;
                    }
                    System.out.println(Ansi.dim("⏺ " + t.name() + "  " + Ansi.fit(t.argsSummary(), 120)));
                }
                case RunEvent.ToolFinished f -> {
                    String line = "  ↳ " + (f.ok() ? "ok" : "failed") + " (" + f.durationMs() + "ms) "
                            + Ansi.fit(f.resultPreview().replace('\n', ' '), 120);
                    System.out.println(f.ok() ? Ansi.dim(line) : Ansi.red(line));
                    if (!f.ok() && f.resultPreview().contains("non-interactive mode") && !hinted) {
                        hinted = true;
                        System.out.println(Ansi.yellow("  ⚠ 该操作需要人工确认，非交互模式已拒绝；确需执行请加 --yes"));
                    }
                }
                case RunEvent.RunFinished f -> {
                    finalText = f.text();
                    System.out.println(printed ? "" : f.text());
                }
                case RunEvent.RunFailed f -> {
                    System.out.println(Ansi.red("run_failed: " + f.error()));
                    failed = 1;
                }
                case RunEvent.RunAborted a -> {
                    System.out.println(Ansi.red("run_aborted: " + a.reason()));
                    failed = 1;
                }
                default -> {
                }
            }
        }
    }
}
