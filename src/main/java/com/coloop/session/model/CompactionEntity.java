package com.coloop.session.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** {@code compactions} 表的行：前 {@code coverageToSeq} 条历史消息被 {@code summary} 替代。 */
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
