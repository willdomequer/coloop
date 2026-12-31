package com.coloop.cron.tool;

import java.util.List;
import java.util.Map;

import com.coloop.cron.model.CronJob;
import com.coloop.cron.model.ScheduleException;
import com.coloop.cron.service.CronService;
import com.coloop.tool.core.Capability;
import com.coloop.tool.core.Param;
import com.coloop.tool.core.Tool;
import com.coloop.tool.core.ToolContext;
import com.coloop.tool.core.ToolSpec;

import lombok.Data;

/** cron_add, cron_list, cron_remove: let the agent schedule recurring tasks. */
public final class CronTools {
    private CronTools() {
    }

    public static List<Tool<?>> all() {
        return List.of(new Add(), new ListTool(), new Remove());
    }

    static CronService store(ToolContext ctx) {
        return ctx.services().require(CronService.class, "cron (needs session storage)");
    }

    @Data
    public static class AddArgs {
        @Param(value = "5-field cron ('0 9 * * 1-5'), 'every 30m' (min 1 minute), or '@once 2026-12-31T09:00'", required = true)
        private String schedule;
        @Param(value = "what the agent should do each time; must be self-contained (no chat history)", required = true)
        private String prompt;
        private String name = "";
        @Param("IANA tz, e.g. Asia/Shanghai (default: gateway local time)")
        private String timezone;
        @Param("optional 'channel:peer', e.g. 'wecom:zhangsan' or 'webhook:default'")
        @com.fasterxml.jackson.annotation.JsonProperty("deliver_to")
        private String deliverTo;
        @Param(value = "fresh (default) or persistent (keeps history across runs)", allowed = {"fresh", "persistent"})
        @com.fasterxml.jackson.annotation.JsonProperty("session_mode")
        private String sessionMode = "fresh";
    }

    @Data
    public static class ListArgs {
    }

    @Data
    public static class RemoveArgs {
        @Param(required = true)
        @com.fasterxml.jackson.annotation.JsonProperty("job_id")
        private String jobId;
    }

    public static Map<String, Object> delivery(String deliverTo) {
        if (deliverTo == null || deliverTo.isBlank()) {
            return null;
        }
        int i = deliverTo.indexOf(':');
        String channel = (i < 0 ? deliverTo : deliverTo.substring(0, i)).strip();
        String peer = i < 0 ? "" : deliverTo.substring(i + 1).strip();
        return Map.of("channel", channel, "peer_id", peer.isEmpty() ? "default" : peer);
    }

    static final class Add implements Tool<AddArgs> {
        public ToolSpec spec() {
            return ToolSpec.builder().name("cron_add").argsType(AddArgs.class).capability(Capability.AGENT)
                    .parallelSafe(false)
                    .description("Create a scheduled agent task (runs unattended at the given schedule).").build();
        }

        public String call(ToolContext ctx, AddArgs a) {
            if (ctx.services().isUntrusted()) {
                return "error: refused — this turn used network content; ask the user to confirm the schedule in a new message";
            }
            Map<String, Object> d = delivery(a.getDeliverTo());
            CronJob job;
            try {
                job = store(ctx).add(a.getSchedule(), a.getPrompt(), a.getName(), a.getTimezone(), a.getSessionMode(),
                        null, List.of(), d, "agent:" + ctx.getSessionId(), null);
            } catch (ScheduleException e) {
                return "error: " + e.getMessage();
            }
            String where = d != null ? ", results delivered to " + a.getDeliverTo() : ", results kept in `coloop cron logs`";
            return "created cron job " + job.getId() + " (" + job.getSchedule() + "); next run at " + job.getNextRunAt()
                    + " UTC" + where;
        }
    }

    static final class ListTool implements Tool<ListArgs> {
        public ToolSpec spec() {
            return ToolSpec.builder().name("cron_list").argsType(ListArgs.class).capability(Capability.AGENT)
                    .parallelSafe(true).description("List scheduled tasks.").build();
        }

        public String call(ToolContext ctx, ListArgs a) {
            List<CronJob> jobs = store(ctx).list();
            if (jobs.isEmpty()) {
                return "no scheduled tasks";
            }
            StringBuilder sb = new StringBuilder();
            for (CronJob j : jobs) {
                sb.append(sb.isEmpty() ? "" : "\n").append("- ").append(j.getId()).append(" [")
                        .append(j.isEnabled() ? "on" : "off").append("] ").append(j.getSchedule()).append(" — ")
                        .append(j.getName()).append("; next ").append(j.getNextRunAt() == null ? "-" : j.getNextRunAt())
                        .append("; last ").append(j.getLastStatus() == null ? "-" : j.getLastStatus());
            }
            return sb.toString();
        }
    }

    static final class Remove implements Tool<RemoveArgs> {
        public ToolSpec spec() {
            return ToolSpec.builder().name("cron_remove").argsType(RemoveArgs.class).capability(Capability.AGENT)
                    .parallelSafe(false).description("Delete a scheduled task by id.").build();
        }

        public String call(ToolContext ctx, RemoveArgs a) {
            return store(ctx).remove(a.getJobId()) ? "removed " + a.getJobId() : "error: no job '" + a.getJobId() + "'";
        }
    }
}
