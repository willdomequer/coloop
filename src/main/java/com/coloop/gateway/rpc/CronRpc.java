package com.coloop.gateway.rpc;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.coloop.cron.model.CronJob;
import com.coloop.cron.model.ScheduleException;
import com.coloop.cron.service.CronScheduler;
import com.coloop.cron.service.CronService;
import com.coloop.cron.tool.CronTools;
import com.coloop.gateway.protocol.ProtocolException;
import com.coloop.gateway.service.GatewayService;

/** 定时任务 RPC：cron.list, cron.add, cron.remove, cron.toggle, cron.run, cron.logs. */
public class CronRpc implements RpcHandler {
    private final CronService cron;
    private final java.util.function.Supplier<CronScheduler> scheduler;

    public CronRpc(CronService cron, java.util.function.Supplier<CronScheduler> scheduler) {
        this.cron = cron;
        this.scheduler = scheduler;
    }

    @Override
    public Set<String> methods() {
        return Set.of("cron.list", "cron.add", "cron.remove", "cron.toggle", "cron.run", "cron.logs");
    }

    @Override
    @SuppressWarnings("unchecked")
    public Object handle(String method, Map<String, Object> p, GatewayService.ClientInfo client) {
        if (cron == null) {
            throw new ProtocolException("unavailable", "cron is disabled (needs session storage)");
        }
        CronScheduler sch = scheduler.get();
        String id = RpcHandler.str(p.get("id"));
        switch (method) {
            case "cron.list" -> {
                Set<String> running = sch != null ? sch.runningIds() : Set.of();
                return Map.of("jobs", cron.list().stream().map(j -> {
                    Map<String, Object> m = new LinkedHashMap<>(CronService.toMap(j));
                    m.put("running", running.contains(j.getId()));
                    return m;
                }).toList());
            }
            case "cron.add" -> {
                try {
                    List<String> skills = p.get("skills") instanceof List<?> l ? (List<String>) l : List.of();
                    CronJob job = cron.add(RpcHandler.str(p.get("schedule")), RpcHandler.str(p.get("prompt")),
                            RpcHandler.str(p.get("name")), (String) p.get("timezone"), RpcHandler.str(p.get("sessionMode")),
                            (String) p.get("model"), skills, CronTools.delivery((String) p.get("deliverTo")), "user", null);
                    return CronService.toMap(job);
                } catch (ScheduleException e) {
                    throw new ProtocolException("bad_request", e.getMessage());
                }
            }
            case "cron.remove" -> {
                if (!cron.remove(id)) {
                    throw new ProtocolException("not_found", "no job " + id);
                }
                return Map.of();
            }
            case "cron.toggle" -> {
                CronJob j = cron.setEnabled(id, !Boolean.FALSE.equals(p.getOrDefault("enabled", true)));
                if (j == null) {
                    throw new ProtocolException("not_found", "no job " + id);
                }
                return CronService.toMap(j);
            }
            case "cron.run" -> {
                if (sch == null) {
                    throw new ProtocolException("unavailable", "scheduler is not running");
                }
                try {
                    return sch.runNow(id);
                } catch (IllegalArgumentException e) {
                    throw new ProtocolException("not_found", "no job " + id);
                }
            }
            case "cron.logs" -> {
                return Map.of("runs", cron.runs(id, RpcHandler.intOr(p.get("limit"), 20)));
            }
            default -> throw new IllegalStateException(method);
        }
    }
}
