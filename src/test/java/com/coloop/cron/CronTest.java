package com.coloop.cron;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Consumer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;

import com.coloop.TestContext;
import com.coloop.agent.service.AgentLoop;
import com.coloop.config.ColoopConfig;
import com.coloop.cron.model.CronJob;
import com.coloop.cron.model.CronRun;
import com.coloop.cron.model.ScheduleException;
import com.coloop.cron.service.CronScheduler;
import com.coloop.cron.service.CronService;
import com.coloop.cron.service.Schedule;
import com.coloop.cron.tool.CronTools;
import com.coloop.llm.model.ChatRequest;
import com.coloop.llm.model.LlmEvent;
import com.coloop.llm.provider.FakeProvider;
import com.coloop.llm.provider.ModelRouter;
import com.coloop.llm.provider.Provider;
import com.coloop.security.ApprovalService;
import com.coloop.session.service.SessionService;
import com.coloop.tool.core.Tool;
import com.coloop.tool.core.ToolContext;
import com.coloop.tool.core.ToolRegistry;
import com.coloop.tool.core.ToolServices;

class CronTest extends TestContext {
    static final ZonedDateTime T0 = ZonedDateTime.of(2026, 12, 28, 8, 59, 30, 0, ZoneOffset.UTC); // a Monday

    @Autowired
    CronService cron;
    @Autowired
    SessionService sessions;
    @TempDir
    Path ws;

    @BeforeEach
    void clean() {
        cron.list().forEach(j -> cron.remove(j.getId()));
    }

    static ZonedDateTime utc(String s) {
        return ZonedDateTime.parse(s).withZoneSameInstant(ZoneOffset.UTC);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '¦', value = {
            "* * * * *¦2026-12-28T09:00Z",
            "*/15 * * * *¦2026-12-28T09:00Z",
            "30 9 * * 1-5¦2026-12-28T09:30Z",
            "0 9 * * sat¦2027-01-02T09:00Z",
            "0 0 1 * *¦2027-01-01T00:00Z",
            "@daily¦2026-12-29T00:00Z",
            "0 12 * * 7¦2027-01-03T12:00Z"})
    void cronNext(String expr, String expected) {
        assertThat(Schedule.parse(expr).nextAfter(T0, null).toInstant()).isEqualTo(utc(expected).toInstant());
    }

    @Test
    void timezoneEveryAndOnce() {
        assertThat(Schedule.parse("0 9 * * *").nextAfter(T0, "Asia/Shanghai").toInstant())
                .isEqualTo(utc("2026-12-29T01:00Z").toInstant());
        assertThat(Schedule.parse("every 30m").nextAfter(T0, null)).isEqualTo(T0.plusMinutes(30));
        Schedule once = Schedule.parse("@once 2026-12-31T09:00+08:00");
        assertThat(once.nextAfter(T0, null).toInstant()).isEqualTo(utc("2026-12-31T01:00Z").toInstant());
        assertThat(once.nextAfter(utc("2027-01-01T00:00Z"), null)).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "* * *", "61 * * * *", "every 10s", "every 0m", "*/0 * * * *", "@once soon", "0 25 * * *",
            "x * * * *"})
    void invalidSchedules(String bad) {
        assertThatThrownBy(() -> Schedule.parse(bad)).isInstanceOf(ScheduleException.class);
    }

    @Test
    void describe() {
        assertThat(Schedule.parse("every 2h").describe()).isEqualTo("每 2 小时");
        assertThat(Schedule.parse("*/5 * * * *").describe()).isEqualTo("cron */5 * * * *");
    }

    // ---------------------------------------------------------------- store + scheduler
    CronJob add(String schedule, String prompt, Map<String, Object> delivery) {
        return cron.add(schedule, prompt, null, null, null, null, List.of(), delivery, "test", null);
    }

    AgentLoop loop(Provider p) {
        ToolRegistry reg = new ToolRegistry();
        CronTools.all().forEach(reg::register);
        return new AgentLoop(new ModelRouter(Map.entry("fake:m", p), List.of(), 1, 0), reg, ws, new ColoopConfig(),
                sessions, new ApprovalService(null, 5, List.of(), null), null, null);
    }

    CronScheduler scheduler(AgentLoop loop, BiFunction<CronJob, String, String> deliver, List<String> phases) {
        return new CronScheduler(loop, cron, deliver, (phase, p) -> phases.add(phase), 30, 30, ws, null);
    }

    static void await(CronScheduler s, List<String> ids) throws Exception {
        // the futures are registered synchronously by tick(); wait for each started job to finish
        long deadline = System.currentTimeMillis() + 5000;
        while (ids.stream().anyMatch(s.runningIds()::contains) && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertThat(s.runningIds()).doesNotContainAnyElementsOf(ids);
    }

    @Test
    void storeAddListRemoveAndValidation() {
        CronJob j = cron.add("every 1m", "报告时间", "tick", null, null, null, List.of(), null, "test", null);
        assertThat(j.getNextRunAt()).isNotNull();
        assertThat(cron.get(j.getId().substring(0, 4)).getId()).isEqualTo(j.getId());
        assertThat(cron.list()).extracting(CronJob::getId).containsExactly(j.getId());
        assertThatThrownBy(() -> add("@once 2000-01-01T00:00", "past", null)).isInstanceOf(ScheduleException.class);
        assertThatThrownBy(() -> add("every 1m", "  ", null)).isInstanceOf(ScheduleException.class);
        assertThat(cron.setEnabled(j.getId(), false).isEnabled()).isFalse();
        assertThat(cron.remove(j.getId())).isTrue();
        assertThat(cron.list()).isEmpty();
    }

    @Test
    void schedulerRunsDueJobAndDelivers() throws Exception {
        FakeProvider p = FakeProvider.of(List.of("现在是 9 点"));
        CronJob job = add("* * * * *", "报告时间", Map.of("channel", "webhook", "peer_id", "default"));
        List<String> sent = new ArrayList<>();
        List<String> phases = new java.util.concurrent.CopyOnWriteArrayList<>();
        CronScheduler s = scheduler(loop(p), (j, text) -> {
            sent.add(j.getId() + ":" + text);
            return "webhook:default ok";
        }, phases);
        ZonedDateTime due = ZonedDateTime.parse(job.getNextRunAt()).plusSeconds(1);
        List<String> started = s.tick(due);
        assertThat(started).containsExactly(job.getId());
        await(s, started);
        assertThat(sent).containsExactly(job.getId() + ":现在是 9 点");
        CronRun run = cron.runs(job.getId(), 10).getFirst();
        assertThat(run.getStatus()).isEqualTo("ok");
        assertThat(run.getDelivered()).isEqualTo("webhook:default ok");
        assertThat(run.getOutput()).isEqualTo("现在是 9 点");
        String sentPrompt = String.valueOf(p.getCalls().getFirst().getMessages().getLast().get("content"));
        assertThat(sentPrompt).contains("Scheduled task").contains("报告时间");
        assertThat(sessions.get(run.getSessionId()).getKind()).isEqualTo("cron");
        CronJob after = cron.get(job.getId());
        assertThat(after.getLastStatus()).isEqualTo("ok");
        assertThat(ZonedDateTime.parse(after.getNextRunAt())).isAfter(due);
        assertThat(phases).containsExactly("start", "end");
    }

    @Test
    void missedFiresCollapseIntoOneRun() throws Exception {
        FakeProvider p = FakeProvider.of(List.of("caught up"), List.of("never"));
        CronJob job = add("* * * * *", "x", null);
        CronScheduler s = scheduler(loop(p), null, new ArrayList<>());
        ZonedDateTime later = ZonedDateTime.parse(job.getNextRunAt()).plusHours(1).plusSeconds(5);
        assertThat(CronScheduler.countMissed(job, later)).isEqualTo(60);
        await(s, s.tick(later));
        assertThat(p.getCalls()).hasSize(1);
        assertThat(cron.runs(job.getId(), 10).getFirst().getMissed()).isEqualTo(60);
        assertThat(ZonedDateTime.parse(cron.get(job.getId()).getNextRunAt())).isAfter(later);
        assertThat(s.tick(later.plusSeconds(10))).isEmpty();
    }

    @Test
    void noReentryWhileRunning() throws Exception {
        CountDownLatch gate = new CountDownLatch(1);
        FakeProvider inner = FakeProvider.of(List.of("done"));
        Provider slow = new Provider() {
            @Override
            public void stream(ChatRequest request, Consumer<LlmEvent> sink) {
                try {
                    gate.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                inner.stream(request, sink);
            }
        };
        CronJob job = add("* * * * *", "slow", null);
        CronScheduler s = scheduler(loop(slow), null, new ArrayList<>());
        ZonedDateTime t = ZonedDateTime.parse(job.getNextRunAt()).plusSeconds(1);
        assertThat(s.tick(t)).containsExactly(job.getId());
        assertThat(s.tick(t.plusMinutes(2))).isEmpty(); // due again, but still running → skipped
        gate.countDown();
        await(s, List.of(job.getId()));
    }

    @Test
    void onceJobDisablesItselfAndFailuresAreRecorded() throws Exception {
        ZonedDateTime at = ZonedDateTime.now(ZoneOffset.UTC).plusMinutes(5).truncatedTo(ChronoUnit.SECONDS);
        CronJob job = add("@once " + at.toOffsetDateTime(), "one shot", Map.of("channel", "x", "peer_id", "y"));
        CronScheduler s = scheduler(loop(FakeProvider.of()), (j, text) -> {
            throw new IllegalStateException("no route");
        }, new ArrayList<>()); // provider script is empty → run fails
        await(s, s.tick(at.plusSeconds(1)));
        CronJob j = cron.get(job.getId());
        assertThat(j.isEnabled()).isFalse();
        assertThat(j.getNextRunAt()).isNull();
        CronRun run = cron.runs(job.getId(), 10).getFirst();
        assertThat(run.getStatus()).isEqualTo("error");
        assertThat(run.getDelivered()).startsWith("failed");
    }

    @Test
    void runNowDoesNotMoveSchedule() {
        CronJob job = add("0 3 * * *", "nightly", null);
        CronScheduler s = scheduler(loop(FakeProvider.of(List.of("manual ok"))), null, new ArrayList<>());
        Map<String, Object> r = s.runNow(job.getId());
        assertThat(r).containsEntry("status", "ok").containsEntry("text", "manual ok");
        assertThat(cron.get(job.getId()).getNextRunAt()).isEqualTo(job.getNextRunAt());
    }

    // ---------------------------------------------------------------- tools
    @SuppressWarnings("unchecked")
    static String call(String name, ToolContext ctx, Object args) throws Exception {
        Tool<?> t = CronTools.all().stream().filter(x -> x.name().equals(name)).findFirst().orElseThrow();
        return ((Tool<Object>) t).call(ctx, args);
    }

    static CronTools.AddArgs addArgs(String schedule, String prompt, String deliverTo) {
        CronTools.AddArgs a = new CronTools.AddArgs();
        a.setSchedule(schedule);
        a.setPrompt(prompt);
        a.setDeliverTo(deliverTo);
        return a;
    }

    @Test
    void cronTools() throws Exception {
        ToolContext ctx = ToolContext.builder().runId("r").sessionId("s").workspace(ws)
                .services(ToolServices.builder().service(CronService.class, cron).build()).build();
        String out = call("cron_add", ctx, addArgs("every 1m", "ping", "webhook:ops"));
        assertThat(out).startsWith("created cron job").contains("webhook:ops");
        CronJob job = cron.list().getFirst();
        assertThat(job.getDelivery()).isEqualTo(Map.of("channel", "webhook", "peer_id", "ops"));
        assertThat(job.getCreatedBy()).isEqualTo("agent:s");
        assertThat(call("cron_add", ctx, addArgs("every 10s", "x", null))).contains("error");
        assertThat(call("cron_list", ctx, new CronTools.ListArgs())).contains(job.getId());
        ToolContext untrusted = ctx.toBuilder().services(ctx.services().toBuilder().untrusted(true).build()).build();
        assertThat(call("cron_add", untrusted, addArgs("every 5m", "x", null))).contains("refused");
        CronTools.RemoveArgs rm = new CronTools.RemoveArgs();
        rm.setJobId(job.getId());
        assertThat(call("cron_remove", ctx, rm)).startsWith("removed");
    }
}
