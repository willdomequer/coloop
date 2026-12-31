package com.coloop.session.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Row of {@code compactions}: the first {@code coverageToSeq} history messages are replaced by {@code summary}. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CompactionEntity {
    private Long id;
    private String sessionId;
    private int coverageToSeq;
    private String summary;
    private Integer tokensBefore;
    private Integer tokensAfter;
    private String createdAt;
}
