package com.coloop.session.model;

import lombok.Data;

/** 单个会话的 {@code runs} 汇总。 */
@Data
public class UsageTotals {
    private int runs;
    private long inputTokens;
    private long outputTokens;
    private long turns;
}
