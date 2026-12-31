package com.coloop.audit.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Row of {@code runs_audit}: who/when/what tool/verdict. Never prompt or tool content. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AuditEntry {
    private Long id;
    private String ts;
    private String sessionId;
    private String runId;
    private String kind;
    private String tool;
    private String verdict;
    private String rule;
    private String detail;
}
