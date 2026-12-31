package com.coloop.cron.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Row of {@code cron_runs}. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CronRun {
    private Long id;
    private String jobId;
    private String runId;
    private String sessionId;
    private String startedAt;
    private String finishedAt;
    private String status;
    private String output;
    private String delivered;
    private int missed;
}
