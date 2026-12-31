package com.coloop.session.model;

/** A full-text search hit; matched terms in {@code snippet} are wrapped in « ». */
public record SearchHit(String sessionId, int seq, String role, String snippet, String runId, String createdAt,
                        String title) {
}
