package com.coloop.audit.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** {@code runs_audit} 表的一行：谁/何时/哪个工具/裁决结果。绝不包含 prompt 或工具内容。 */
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
