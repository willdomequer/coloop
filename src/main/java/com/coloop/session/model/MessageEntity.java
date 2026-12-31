package com.coloop.session.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Row of {@code messages}: the full OpenAI-format message is kept in {@code contentJson}. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class MessageEntity {
    private Long id;
    private String sessionId;
    private int seq;
    private String role;
    private String contentJson;
    private String toolCallId;
    private String name;
    @Builder.Default
    private String origin = "owner";
    private String runId;
    private String createdAt;
    /** joined from sessions in search results */
    private String title;
}
