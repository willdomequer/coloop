package com.coloop.cli.command;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.Callable;

import com.coloop.agent.service.AgentLoop;
import com.coloop.app.AgentRuntime;
import com.coloop.cli.CliSupport;
import com.coloop.cli.term.Ansi;
import com.coloop.common.ColoopHome;
import com.coloop.config.ColoopConfig;
import com.coloop.cron.model.CronJob;
import com.coloop.cron.model.CronRun;
import com.coloop.cron.model.ScheduleException;
import com.coloop.cron.service.CronScheduler;
import com.coloop.cron.service.CronService;
import com.coloop.cron.tool.CronTools;
import com.coloop.plugin.PluginInfo;
import com.coloop.plugin.PluginService;
import com.coloop.tool.builtin.AgentTools;
import com.coloop.tool.builtin.FileTools;
import com.coloop.tool.builtin.ShellTool;
import com.coloop.tool.builtin.WebFetchTool;
import com.coloop.tool.core.ToolRegistry;

import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

/** {@code coloop cron …}、{@code coloop plugin list}、{@code coloop channels …}。 */
public final class ExtensionCommands {
    private ExtensionCommands() {
    }

    // ------------------------------------------------------------------ 定时任务
    @Command(name = "cron", description = "Scheduled agent tasks (run by `coloop gateway start`).",
            subcommands = {Cron.ListJobs.class, Cron.Add.class, Cron.Remove.class, Cron.Enable.class, Cron.Run.class, Cron.Logs.class})
    public static class Cron implements Callable<Integer> {
        @Override
        public Integer call() {
            new picocli.CommandLine(this).usage(System.out);
            return 0;
        }

        static CliSupport.Services open() {
            CliSupport.Services s = CliSupport.open();
            if (!s.config().getStorage().isEnabled()) {
                s.close();
                throw new CliSupport.CliExit(1, "cron needs session storage ([storage] enabled = true)");
            }
            return s;
        }

        static CronJob job(CronService cron, String id) {
            CronJob j = cron.get(id);
            if (j == null) {
                throw new CliSupport.CliExit(1, "no job " + id);
            }
            return j;
        }

        @Command(name = "list", description = "List scheduled tasks.")
        public static class ListJobs implements Callable<Integer> {
            @Override
            public Integer call() {
                try (CliSupport.Services s = open()) {
                    List<CronJob> jobs = s.cron().list();
                    if (jobs.isEmpty()) {
                        System.out.println("no scheduled tasks — add one with: coloop cron add \"every 1h\" \"...\"");
                    }
                    for (CronJob j : jobs) {
                        String next = j.getNextRunAt() != null ? CliSupport.local(j.getNextRunAt()) : "-";
                        String deliver = j.getDelivery() != null ? " → " + j.getDelivery().get("channel") + ":" + j.getDelivery().get("peer_id") : "";
                        System.out.println(j.getId() + "  " + (j.isEnabled() ? Ansi.green("on ") : Ansi.dim("off")) + "  "
                                + String.format("%-16s", j.getSchedule()) + " next " + next + "  last "
                                + String.format("%-8s", j.getLastStatus() != null ? j.getLastStatus() : "-") + " " + j.getName() + deliver);
                    }
                    return 0;
                }
            }
        }

        @Command(name = "add", description = "Create a scheduled task. It runs while `coloop gateway start` is running.")
        public static class Add implements Callable<Integer> {
            @Parameters(index = "0", description = "'*/5 * * * *', 'every 30m', '@daily', '@once 2026-12-31T09:00'")
            String schedule;
            @Parameters(index = "1", description = "what the agent should do each time")
            String prompt;
            @Option(names = {"-n", "--name"})
            String name = "";
            @Option(names = "--tz", description = "IANA time zone, e.g. Asia/Shanghai")
            String tz;
            @Option(names = {"-d", "--deliver"}, description = "channel:peer, e.g. webhook:default")
            String deliver;
            @Option(names = {"-m", "--model"})
            String model;
            @Option(names = "--skill", description = "attach a skill's text (repeatable)")
            List<String> skills = new ArrayList<>();
            @Option(names = "--persistent", description = "keep one session across runs")
            boolean persistent;

            @Override
            public Integer call() {
                try (CliSupport.Services s = open()) {
                    CronJob j;
                    try {
                        j = s.cron().add(schedule, prompt, name, tz, persistent ? "persistent" : "fresh", model, skills,
                                CronTools.delivery(deliver), "cli", null);
                    } catch (ScheduleException e) {
                        throw new CliSupport.CliExit(2, e.getMessage());
                    }
                    System.out.println("created " + j.getId() + ": " + j.getSchedule() + " — next run " + CliSupport.local(j.getNextRunAt()));
                    return 0;
                }
            }
        }

        @Command(name = "remove", description = "Delete a scheduled task.")
        public static class Remove implements Callable<Integer> {
            @Parameters(index = "0")
            String jobId;

            @Override
            public Integer call() {
                try (CliSupport.Services s = open()) {
                    if (!s.cron().remove(jobId)) {
                        throw new CliSupport.CliExit(1, "no job " + jobId);
                    }
                    System.out.println("removed " + jobId);
                    return 0;
                }
            }
        }

        @Command(name = "enable", description = "Enable (or --off: disable) a task.")
        public static class Enable implements Callable<Integer> {
            @Parameters(index = "0")
            String jobId;
            @Option(names = "--off", description = "disable instead")
            boolean off;

            @Override
            public Integer call() {
                try (CliSupport.Services s = open()) {
                    if (s.cron().setEnabled(jobId, !off) == null) {
                        throw new CliSupport.CliExit(1, "no job " + jobId);
                    }
                    System.out.println(jobId + ": " + (off ? "off" : "on"));
                    return 0;
                }
            }
        }

        @Command(name = "run", description = "Run a task once now, in this process, and print the result.")
        public static class Run implements Callable<Integer> {
            @Parameters(index = "0")
            String jobId;

            @Override
            public Integer call() {
                try (CliSupport.Services s = open()) {
                    ColoopConfig cfg = s.config();
                    CronJob j = job(s.cron(), jobId);
                    Path home = ColoopHome.ensure();
                    AgentLoop loop = AgentRuntime.builder().config(cfg).workspace(home).sessions(s.sessions()).audit(s.audit())
                            .cron(s.cron()).build().getLoop();
                    Map<String, Object> r = new CronScheduler(loop, s.cron(), null, null, cfg.getCron().getTickS(),
                            cfg.getCron().getRunTimeoutS(), home, null).runNow(j.getId());
                    boolean ok = "ok".equals(r.get("status"));
                    System.out.println((ok ? Ansi.green("ok") : Ansi.red(String.valueOf(r.get("status")))) + "  session " + r.get("sessionKey"));
                    System.out.println(r.get("text"));
                    return ok ? 0 : 1;
                }
            }
        }

        @Command(name = "logs", description = "Recent runs of a task, with their output.")
        public static class Logs implements Callable<Integer> {
            @Parameters(index = "0")
            String jobId;
            @Option(names = {"-n", "--limit"})
            int limit = 10;

            @Override
            public Integer call() {
                try (CliSupport.Services s = open()) {
                    CronJob j = job(s.cron(), jobId);
                    for (CronRun r : s.cron().runs(j.getId(), limit)) {
                        String missed = r.getMissed() > 0 ? " (+" + r.getMissed() + " missed)" : "";
                        System.out.println(Ansi.bold(CliSupport.local(r.getStartedAt())) + "  "
                                + (r.getStatus() != null ? r.getStatus() : "running") + missed
                                + (r.getDelivered() != null ? "  → " + r.getDelivered() : ""));
                        if (r.getOutput() != null && !r.getOutput().isEmpty()) {
                            String out = "  " + r.getOutput().replace("\n", "\n  ");
                            System.out.println(out.substring(0, Math.min(1500, out.length())));
                        }
                    }
                    return 0;
                }
            }
        }
    }

    // ------------------------------------------------------------------ 插件
    @Command(name = "plugin", description = "Plugins (jars in ~/.coloop-java/plugins, <workspace>/.coloop/plugins, classpath).",
            subcommands = Plugin.ListPlugins.class)
    public static class Plugin implements Callable<Integer> {
        @Override
        public Integer call() {
            new picocli.CommandLine(this).usage(System.out);
            return 0;
        }

        @Command(name = "list", description = "Discover and load plugins, and show what each one registered.")
        public static class ListPlugins implements Callable<Integer> {
            @Option(names = {"-w", "--workspace"})
            Path workspace = Path.of(".");

            @Override
            public Integer call() {
                ColoopConfig cfg = CliSupport.loadConfig();
                ToolRegistry reg = new ToolRegistry(); // 内置工具在前：插件不能悄悄覆盖它们
                FileTools.all().forEach(reg::register);
                reg.register(new ShellTool());
                reg.register(new WebFetchTool());
                AgentTools.all().forEach(reg::register);
                PluginService pm = new PluginService();
                Path home = ColoopHome.ensure();
                pm.loadAll(reg, home, workspace.toAbsolutePath().normalize(), cfg.getPlugins());
                if (pm.getPlugins().isEmpty()) {
                    System.out.println("no plugins found (put plugin jars in " + home.resolve("plugins") + ")");
                }
                for (PluginInfo p : pm.getPlugins()) {
                    String state = p.isLoaded() ? Ansi.green("loaded") : Ansi.red(p.getError());
                    String trusted = cfg.getPlugins().getTrusted().contains(p.getName()) ? " trusted" : "";
                    System.out.println(Ansi.bold(p.getName()) + " " + p.getVersion() + " " + Ansi.dim(p.getSource() + trusted) + "  " + state);
                    if (!p.getDescription().isEmpty()) {
                        System.out.println("  " + p.getDescription());
                    }
                    Map<String, List<String>> items = new java.util.LinkedHashMap<>();
                    items.put("tools", p.getTools());
                    items.put("providers", p.getProviders());
                    items.put("channels", p.getChannels());
                    items.put("hooks", new ArrayList<>(new TreeSet<>(p.getHooks())));
                    items.forEach((label, list) -> {
                        if (!list.isEmpty()) {
                            System.out.println("  " + Ansi.dim(label + ":") + " " + String.join(", ", list));
                        }
                    });
                }
                return 0;
            }
        }
    }

    // ------------------------------------------------------------------ 通道
    @Command(name = "channels", description = "Chat channels of the running gateway (WeCom, Telegram, webhook, plugins).",
            subcommands = {Channels.ListChannels.class, Channels.Pair.class})
    public static class Channels implements Callable<Integer> {
        @Override
        public Integer call() {
            new picocli.CommandLine(this).usage(System.out);
            return 0;
        }

        @Command(name = "list", description = "Show active channels, allowed chats / users and pending pairing codes.")
        public static class ListChannels implements Callable<Integer> {
            @Override
            @SuppressWarnings("unchecked")
            public Integer call() {
                List<Map<String, Object>> rows = (List<Map<String, Object>>) GatewayCommand.call("channels.list", Map.of()).get("channels");
                if (rows.isEmpty()) {
                    System.out.println("no channels enabled (see [channels.*] in coloop.toml)");
                }
                for (Map<String, Object> r : rows) {
                    String status = r.get("status") != null ? "  " + Ansi.dim(String.valueOf(r.get("status"))) : "";
                    System.out.println(Ansi.bold(String.valueOf(r.get("name"))) + status);
                    if (r.containsKey("allowed")) {
                        List<String> allowed = (List<String>) r.get("allowed");
                        System.out.println("  allowed: " + (allowed.isEmpty() ? "-" : String.join(", ", allowed)));
                        for (Map<String, Object> p : (List<Map<String, Object>>) r.getOrDefault("pendingPairs", List.of())) {
                            System.out.println("  pending: code " + p.get("code") + " · chat " + p.get("chat"));
                        }
                    }
                }
                return 0;
            }
        }

        @Command(name = "pair", description = "Approve a pairing code shown to a newcomer (telegram, or --channel wecom).")
        public static class Pair implements Callable<Integer> {
            @Parameters(index = "0")
            String code;
            @Option(names = "--channel")
            String channel = "telegram";

            @Override
            public Integer call() {
                Object chat = GatewayCommand.call("channels.pair", Map.of("channel", channel, "code", code)).get("approved");
                System.out.println("approved " + chat + " (until the gateway restarts; add it to allow_from to keep it)");
                return 0;
            }
        }
    }
}
