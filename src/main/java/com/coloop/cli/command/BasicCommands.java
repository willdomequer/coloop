package com.coloop.cli.command;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;

import com.coloop.audit.model.AuditEntry;
import com.coloop.cli.CliSupport;
import com.coloop.cli.term.Ansi;
import com.coloop.common.ColoopHome;
import com.coloop.common.Texts;
import com.coloop.config.ColoopConfig;
import com.coloop.config.ConfigService;
import com.coloop.gateway.service.GatewayProcess;
import com.coloop.session.model.SessionEntity;

import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/** 简单命令：version、init、sessions、audit。 */
public final class BasicCommands {
    private BasicCommands() {
    }

    @Command(name = "version", description = "Print the Coloop version.")
    public static class Version implements Callable<Integer> {
        @Override
        public Integer call() {
            System.out.println("coloop " + ColoopHome.VERSION + " (java)");
            return 0;
        }
    }

    @Command(name = "init", description = "Create the Coloop state directory and default config.")
    public static class Init implements Callable<Integer> {
        @Option(names = {"-m", "--model"}, description = "primary model, e.g. openai:gpt-4o-mini")
        String model;
        @Option(names = "--force", description = "overwrite an existing config")
        boolean force;

        @Override
        public Integer call() throws Exception {
            Path home = ColoopHome.ensure();
            Files.createDirectories(home.resolve("memory"));
            Path cfgPath = ConfigService.configPath();
            if (Files.exists(cfgPath) && !force) {
                System.out.println("config already exists: " + cfgPath + " (use --force to overwrite)");
                return 0;
            }
            ColoopConfig cfg = new ColoopConfig();
            if (model != null) {
                cfg.getModel().setPrimary(model);
            }
            cfg.getGateway().setToken(GatewayProcess.newToken());
            ConfigService.save(cfg, cfgPath); // 0600：文件里有 gateway token
            System.out.println("initialized " + home);
            System.out.println("config: " + cfgPath + "  primary=" + cfg.getModel().getPrimary());
            return 0;
        }
    }

    @Command(name = "sessions", description = "List saved conversations (newest first).")
    public static class Sessions implements Callable<Integer> {
        @Option(names = {"-n", "--limit"}, description = "how many to show")
        int limit = 20;
        @Option(names = {"-w", "--workspace"}, description = "only this workspace")
        Path workspace;

        @Override
        public Integer call() {
            try (CliSupport.Services s = CliSupport.open()) {
                if (s.sessions() == null) {
                    System.out.println("storage disabled");
                    return 0;
                }
                List<SessionEntity> rows = s.sessions().listRecent(limit,
                        workspace != null ? workspace.toAbsolutePath().normalize() : null);
                if (rows.isEmpty()) {
                    System.out.println("no sessions yet");
                }
                for (SessionEntity si : rows) {
                    System.out.println(Texts.truncate(si.getId(), 8) + "  " + Texts.truncate(CliSupport.local(si.getUpdatedAt()), 16)
                            + "  " + String.format("%4d", si.getMessageCount()) + " msgs  "
                            + (si.getTitle() == null || si.getTitle().isEmpty() ? "(untitled)" : si.getTitle()) + "  "
                            + Ansi.dim(si.getWorkspace() == null ? "" : si.getWorkspace()));
                }
                return 0;
            }
        }
    }

    @Command(name = "audit", description = "Show the action audit ledger (tool calls, approvals, policy denials; no content).")
    public static class Audit implements Callable<Integer> {
        @Option(names = {"-n", "--limit"}, description = "how many entries")
        int limit = 30;

        @Override
        public Integer call() {
            try (CliSupport.Services s = CliSupport.open()) {
                List<AuditEntry> rows = s.audit().latest(limit);
                for (int i = rows.size() - 1; i >= 0; i--) { // 旧的在上
                    AuditEntry r = rows.get(i);
                    String line = String.format("%s  %-12s %-10s %-20s %-16s %s", CliSupport.local(r.getTs()), r.getKind(),
                            nz(r.getTool()), nz(r.getVerdict()), nz(r.getRule()), nz(r.getDetail()));
                    boolean bad = List.of("deny", "timeout", "non_interactive", "error").contains(r.getVerdict());
                    System.out.println(bad ? Ansi.red(line) : Ansi.dim(line));
                }
                return 0;
            }
        }

        private static String nz(String s) {
            return s == null ? "" : s;
        }
    }
}
