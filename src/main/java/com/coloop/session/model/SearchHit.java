package com.coloop.session.model;

/** 一条全文搜索命中；{@code snippet} 中的匹配词用 « » 包裹。 */
public record SearchHit(String sessionId, int seq, String role, String snippet, String runId, String createdAt,
                        String title) {
}
