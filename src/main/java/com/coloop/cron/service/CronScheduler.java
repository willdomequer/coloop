package com.coloop.cron.service;

import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;

import com.coloop.agent.event.RunEvent;
import com.coloop.agent.model.RunContext;
import com.coloop.agent.service.AgentLoop;
import com.coloop.common.Texts;
import com.coloop.cron.model.CronJob;
import com.coloop.skill.model.Skill;
import com.coloop.tool.core.AbortSignal;

import lombok.extern.slf4j.Slf4j;

/**
 * Ticks every {@code tickS}; runs due jobs in dedicated {@code kind=cron} sessions. Missed fires collapse into a
 * single catch-up run; a job never overlaps itself; results are kept in {@code cron_runs} and optionally delivered.
 */
@Slf4j
public class CronScheduler {
    private final AgentLoop loop;
    private final CronService store;
    /** (job, text) → short delivery note */
    private final BiFunction<CronJob, String, String> deliver;
    /** (phase, payload) */
    private final BiConsumer<String, Map<String, Object>> observer;
    private final double tickS;
    private final double runTimeoutS;
    private final java.nio.file.Path workspace;
    private final Function<CronJob, AgentLoop> loopFactory;
    final Map<String, CompletableFuture<Map<String, Object>>> running = new ConcurrentHashMap<>();
    private volatile Thread ticker;
    private volatile boolean stopping;

    public CronScheduler(AgentLoop loop, CronService store, BiFunction<CronJob, String, String> deliver,
                         BiConsumer<String, Map<String, Object>> observer, double tickS, double runTimeoutS,
                         java.nio.file.Path workspace, Function<CronJob, AgentLoop> loopFactory) {
        this.loop = loop;
        this.store = store;
        this.deliver = deliver;
        this.observer = observer;
        this.tickS = tickS;
        this.runTimeoutS = runTimeoutS;
        this.workspace = workspace != null ? workspace : loop.getWorkspace();
        this.loopFactory = loopFactory;
    }

    public java.util.Set<String> runningIds() {
        return running.keySet();
    }

    /** How many scheduled fires were skipped before {@code now} (beyond the one being run). */
    public static int countMissed(CronJob job, ZonedDateTime now) {
        if (job.getNextRunAt() == null) {
            return 0;
        }
        Schedule s = Schedule.parse(job.getSchedule(), Duration.ZERO);
        ZonedDateTime t = ZonedDateTime.parse(job.getNextRunAt());
        int missed = 0;
        while (missed < 1000) {
            ZonedDateTime nxt = s.nextAfter(t, job.getTimezone());
            if (nxt == null || nxt.isAfter(now)) {
                break;
            }
            missed++;
            t = nxt;
        }
        return missed;
    }

    public synchronized void start() {
        if (ticker != null) {
            return;
        }
        stopping = false;
        ticker = Thread.ofVirtual().name("cron-scheduler").start(() -> {
            while (!stopping) {
                try {
                    tick(null);
                } catch (RuntimeException e) {
                    log.error("cron tick failed", e);
                }
                try {
                    Thread.sleep((long) (tickS * 1000));
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
    }

    public void stop(double graceS) {
        stopping = true;
        if (ticker != null) {
            ticker.interrupt();
        }
        try {
            CompletableFuture.allOf(running.values().toArray(CompletableFuture[]::new))
                    .get((long) (graceS * 1000), TimeUnit.MILLISECONDS);
        } catch (InterruptedException | ExecutionException | TimeoutException e) {
            running.values().forEach(f -> f.cancel(true));
        }
    }

    /** Start every due job that isn't already running; returns the started job ids. */
    public List<String> tick(ZonedDateTime now) {
        ZonedDateTime t = now != null ? now : ZonedDateTime.now(ZoneOffset.UTC);
        List<String> started = new ArrayList<>();
        for (CronJob job : store.due(t)) {
            if (running.containsKey(job.getId())) {
                continue; // no re-entry
            }
            int missed = countMissed(job, t);
            CompletableFuture<Map<String, Object>> f = new CompletableFuture<>();
            running.put(job.getId(), f);
            Thread.ofVirtual().name("cron-" + job.getId()).start(() -> complete(f, () -> runJob(job, t, missed, false)));
            started.add(job.getId());
        }
        return started;
    }

    public Map<String, Object> runNow(String jobId) {
        CronJob job = store.get(jobId);
        if (job == null) {
            throw new IllegalArgumentException("no job " + jobId);
        }
        if (running.containsKey(job.getId())) {
            return Map.of("jobId", job.getId(), "status", "already_running");
        }
        CompletableFuture<Map<String, Object>> f = new CompletableFuture<>();
        running.put(job.getId(), f);
        complete(f, () -> runJob(job, ZonedDateTime.now(ZoneOffset.UTC), 0, true));
        return f.join();
    }

    private static void complete(CompletableFuture<Map<String, Object>> f, java.util.function.Supplier<Map<String, Object>> s) {
        try {
            f.complete(s.get());
        } catch (RuntimeException e) {
            f.completeExceptionally(e);
        }
    }

    String sessionId(CronJob job) {
        return "persistent".equals(job.getSessionMode()) ? "cron-" + job.getId()
                : "cron-" + job.getId() + "-" + Texts.shortId(8);
    }

    String prompt(CronJob job) {
        List<String> parts = new ArrayList<>();
        parts.add("[Scheduled task “" + job.getName() + "” (" + job.getSchedule() + ") — running unattended; nobody can "
                + "answer questions or approve risky commands. Do the task and reply with the result.]");
        if (loop.getSkills() != null) {
            for (String name : job.getSkills()) {
                Skill sk = loop.getSkills().get(name);
                if (sk != null) {
                    parts.add("<skill name=\"" + name + "\">\n" + sk.body() + "\n</skill>");
                }
            }
        }
        parts.add(job.getPrompt());
        return String.join("\n\n", parts);
    }

    Map<String, Object> runJob(CronJob job, ZonedDateTime now, int missed, boolean manual) {
        AgentLoop agent = loopFactory != null ? loopFactory.apply(job) : loop;
        String runId = Texts.newId();
        String sid = sessionId(job);
        long logId = manual ? store.markManualStarted(job, runId, sid) : store.markStarted(job, runId, sid, missed, now);
        if (agent.getStore() != null) {
            agent.getStore().ensureSession(sid, workspace, "⏰ " + job.getName(), "main", "cron:" + job.getId(), "cron");
        }
        RunContext rc = RunContext.builder().runId(runId).sessionId(sid).workspace(workspace)
                .permissionMode(agent.getConfig().getPermissions().getMode()).modelOverride(job.getModel()).build();
        if ("persistent".equals(job.getSessionMode()) && agent.getStore() != null) {
            AgentLoop.restore(agent.getStore(), rc);
            rc.setRunId(runId);
        }
        notify("start", Map.of("jobId", job.getId(), "runId", runId, "sessionKey", sid, "missed", missed));
        String[] result = {"error", ""};
        AbortSignal abort = new AbortSignal();
        Thread worker = Thread.ofVirtual().start(() -> agent.run(rc, prompt(job), abort, ev -> {
            if (ev instanceof RunEvent.RunFinished f) {
                result[0] = "ok";
                result[1] = f.text();
            } else if (ev instanceof RunEvent.RunFailed f) {
                result[0] = "error";
                result[1] = f.error();
            } else if (ev instanceof RunEvent.RunAborted) {
                result[0] = "aborted";
                result[1] = "aborted";
            }
        }));
        try {
            if (!worker.join(Duration.ofMillis((long) (runTimeoutS * 1000)))) {
                abort.set();
                worker.join(Duration.ofSeconds(5));
                result[0] = "timeout";
                result[1] = "timed out after " + Math.round(runTimeoutS) + "s";
            }
        } catch (InterruptedException e) {
            abort.set();
            Thread.currentThread().interrupt();
            result[0] = "aborted";
            result[1] = "aborted";
        }
        String delivered = null;
        if (job.getDelivery() != null && deliver != null) {
            String body = "ok".equals(result[0]) ? result[1] : "⚠ 定时任务「" + job.getName() + "」" + result[0] + ": " + result[1];
            try {
                delivered = deliver.apply(job, body);
            } catch (RuntimeException e) {
                delivered = "failed: " + e.getMessage();
                log.warn("cron delivery for {} failed: {}", job.getId(), e.getMessage());
            }
        }
        store.markFinished(logId, job.getId(), result[0], result[1], delivered);
        running.remove(job.getId());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("jobId", job.getId());
        out.put("runId", runId);
        out.put("sessionKey", sid);
        out.put("status", result[0]);
        out.put("text", result[1]);
        out.put("delivered", delivered);
        out.put("missed", missed);
        notify("end", out);
        return out;
    }

    private void notify(String phase, Map<String, Object> payload) {
        if (observer != null) {
            try {
                observer.accept(phase, payload);
            } catch (RuntimeException e) {
                log.debug("cron observer failed", e);
            }
        }
    }
}
