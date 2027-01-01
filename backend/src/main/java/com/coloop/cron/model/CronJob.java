package com.coloop.cron.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** {@code cron_jobs} 表的行。JSON 列映射为原始字符串，由 service 解码。 */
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
    /** fresh：每次运行新建会话 | persistent：每个任务共用一个会话 */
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

    /** 由 CronService 解码 */
    @Builder.Default
    private transient List<String> skills = new ArrayList<>();
    /** 投递目标，如 {"channel": "webhook", "peer_id": "..."} */
    private transient Map<String, Object> delivery;
}
