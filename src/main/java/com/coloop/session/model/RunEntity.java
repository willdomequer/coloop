package com.coloop.session.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** {@code runs} 表的行。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RunEntity {
    private String id;
    private String sessionId;
    private String status;
    private String model;
    private String promptHash;
    private int inputTokens;
    private int outputTokens;
    private int turns;
    private String error;
    private String startedAt;
    private String endedAt;
}
