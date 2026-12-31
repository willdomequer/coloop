package com.coloop.audit.service;

import java.util.List;

import org.springframework.stereotype.Service;

import com.coloop.audit.mapper.AuditMapper;
import com.coloop.audit.model.AuditEntry;
import com.coloop.common.Texts;

import lombok.RequiredArgsConstructor;

/** Action ledger: tool calls, approval answers, policy denials. Command content is never stored. */
@Service
@RequiredArgsConstructor
public class AuditService {
    private final AuditMapper auditMapper;

    public void record(String kind, String sessionId, String runId, String tool, String verdict, String rule,
                       String detail) {
        String d = detail == null || detail.isEmpty() ? null : Texts.truncate(detail, 200);
        auditMapper.insert(AuditEntry.builder().ts(Texts.nowIso()).sessionId(sessionId).runId(runId).kind(kind)
                .tool(tool).verdict(verdict).rule(rule).detail(d).build());
    }

    public List<AuditEntry> latest(int limit) {
        return auditMapper.latest(limit);
    }
}
