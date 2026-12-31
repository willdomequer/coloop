package com.coloop.cron.service;

import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.coloop.common.Json;
import com.coloop.common.Texts;
import com.coloop.cron.mapper.CronMapper;
import com.coloop.cron.model.CronJob;
import com.coloop.cron.model.CronRun;
import com.coloop.cron.model.ScheduleException;

import lombok.RequiredArgsConstructor;

/** Scheduled jobs and their run log. */
@Service
@RequiredArgsConstructor
public class CronService {
    static final DateTimeFormatter UTC_SECONDS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX");
    private final CronMapper mapper;

    public static String utc(ZonedDateTime t) {
        return t.withZoneSameInstant(ZoneOffset.UTC).format(UTC_SECONDS);
    }

    public static String computeNext(CronJob job, ZonedDateTime after) {
        ZonedDateTime nxt = Schedule.parse(job.getSchedule(), Duration.ZERO).nextAfter(after, job.getTimezone());
        return nxt == null ? null : utc(nxt);
    }

    private static CronJob decode(CronJob j) {
        if (j == null) {
            return null;
        }
        List<String> skills = new ArrayList<>();
        if (j.getSkillsJson() != null && !j.getSkillsJson().isBlank()) {
            Json.readList(j.getSkillsJson()).forEach(o -> skills.add(String.valueOf(o)));
        }
        j.setSkills(skills);
        j.setDelivery(j.getDeliveryJson() == null || j.getDeliveryJson().isBlank() ? null : Json.readMap(j.getDeliveryJson()));
        return j;
    }

    @Transactional
    public CronJob add(String schedule, String prompt, String name, String timezone, String sessionMode,
                                    String model, List<String> skills, Map<String, Object> delivery, String createdBy,
                                    Duration minInterval) {
        Schedule.parse(schedule, minInterval == null ? Schedule.MIN_INTERVAL : minInterval); // validate
        Schedule.zone(timezone);
        String mode = sessionMode == null || sessionMode.isBlank() ? "fresh" : sessionMode;
        if (!List.of("fresh", "persistent").contains(mode)) {
            throw new ScheduleException("session_mode must be fresh or persistent");
        }
        if (prompt == null || prompt.isBlank()) {
            throw new ScheduleException("prompt is required");
        }
        String p = prompt.strip();
        CronJob job = CronJob.builder().id(Texts.shortId(10)).schedule(String.join(" ", schedule.trim().split("\\s+")))
                .prompt(p).name(name != null && !name.isBlank() ? name.strip() : p.substring(0, Math.min(40, p.length())))
                .timezone(timezone == null || timezone.isBlank() ? null : timezone).sessionMode(mode)
                .model(model == null || model.isBlank() ? null : model)
                .skillsJson(Json.write(skills == null ? List.of() : skills))
                .deliveryJson(delivery == null ? null : Json.write(delivery)).createdBy(createdBy)
                .createdAt(Texts.nowIso()).build();
        job.setNextRunAt(computeNext(job, ZonedDateTime.now(ZoneOffset.UTC)));
        if (job.getNextRunAt() == null) {
            throw new ScheduleException("schedule never fires (one-shot time is in the past)");
        }
        mapper.insertJob(job);
        return get(job.getId());
    }

    /** Exact id, or a unique id prefix. */
    public CronJob get(String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        List<CronJob> rows = mapper.findJobs(id);
        for (CronJob r : rows) {
            if (r.getId().equals(id)) {
                return decode(r);
            }
        }
        return rows.size() == 1 ? decode(rows.getFirst()) : null;
    }

    public List<CronJob> list() {
        return mapper.listJobs().stream().map(CronService::decode).toList();
    }

    public List<CronJob> due(ZonedDateTime now) {
        return mapper.dueJobs(utc(now)).stream().map(CronService::decode).toList();
    }

    @Transactional
    public boolean remove(String id) {
        CronJob job = get(id);
        if (job == null) {
            return false;
        }
        mapper.deleteJob(job.getId());
        return true;
    }

    @Transactional
    public CronJob setEnabled(String id, boolean enabled) {
        CronJob job = get(id);
        if (job == null) {
            return null;
        }
        String next = enabled ? computeNext(job, ZonedDateTime.now(ZoneOffset.UTC)) : job.getNextRunAt();
        mapper.updateEnabled(job.getId(), enabled, next);
        return get(job.getId());
    }

    /** Record a run start and advance next_run_at from now (missed fires collapse into this one). */
    @Transactional
    public long markStarted(CronJob job, String runId, String sessionId, int missed, ZonedDateTime now) {
        mapper.markStarted(job.getId(), computeNext(job, now), Texts.nowIso());
        CronRun run = CronRun.builder().jobId(job.getId()).runId(runId).sessionId(sessionId)
                .startedAt(Texts.nowIso()).missed(missed).build();
        mapper.insertRun(run);
        return run.getId();
    }

    @Transactional
    public long markManualStarted(CronJob job, String runId, String sessionId) {
        mapper.markManualStarted(job.getId(), Texts.nowIso());
        CronRun run = CronRun.builder().jobId(job.getId()).runId(runId).sessionId(sessionId)
                .startedAt(Texts.nowIso()).missed(0).build();
        mapper.insertRun(run);
        return run.getId();
    }

    @Transactional
    public void markFinished(long logId, String jobId, String status, String output, String delivered) {
        mapper.finishRun(CronRun.builder().id(logId).finishedAt(Texts.nowIso()).status(status)
                .output(Texts.truncate(output, 20_000)).delivered(delivered).build());
        mapper.updateLastStatus(jobId, status);
    }

    public List<CronRun> runs(String jobId, int limit) {
        return mapper.runs(jobId, limit);
    }

    /** Wire view used by the gateway console and CLI. */
    public static Map<String, Object> toMap(CronJob j) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("id", j.getId());
        d.put("schedule", j.getSchedule());
        d.put("prompt", j.getPrompt());
        d.put("name", j.getName());
        d.put("timezone", j.getTimezone());
        d.put("session_mode", j.getSessionMode());
        d.put("model", j.getModel());
        d.put("skills", j.getSkills());
        d.put("delivery", j.getDelivery());
        d.put("enabled", j.isEnabled());
        d.put("next_run_at", j.getNextRunAt());
        d.put("last_run_at", j.getLastRunAt());
        d.put("last_status", j.getLastStatus());
        d.put("created_by", j.getCreatedBy());
        d.put("created_at", j.getCreatedAt());
        d.put("describe", Schedule.parse(j.getSchedule(), Duration.ZERO).describe());
        return d;
    }
}
