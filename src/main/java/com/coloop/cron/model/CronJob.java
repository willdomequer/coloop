package com.coloop.cron.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Row of {@code cron_jobs}. JSON columns are mapped as raw strings and decoded by the service. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CronJob {
    private String id;
    @Builder.Default
    private String agentId = "main";
    private String name;
    private String schedule;
    private String timezone;
    private String prompt;
    /** fresh: new session per run | persistent: one session per job */
    @Builder.Default
    private String sessionMode = "fresh";
    private String model;
    private String skillsJson;
    private String deliveryJson;
    @Builder.Default
    private boolean enabled = true;
    private String nextRunAt;
    private String lastRunAt;
    private String lastStatus;
    private String createdBy;
    private String createdAt;

    /** decoded by CronService */
    @Builder.Default
    private transient List<String> skills = new ArrayList<>();
    /** {"channel": "webhook", "peer_id": "..."} */
    private transient Map<String, Object> delivery;
}
