package com.coloop.session.model;

import lombok.Data;

/** Aggregate of {@code runs} for one session. */
@Data
public class UsageTotals {
    private int runs;
    private long inputTokens;
    private long outputTokens;
    private long turns;
}
