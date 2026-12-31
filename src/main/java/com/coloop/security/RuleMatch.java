package com.coloop.security;

/** Verdict of the command analyzer: {@code safe} &lt; {@code danger} &lt; {@code hardline}. */
public record RuleMatch(String verdict, String rule, String reason) {
    public static final String SAFE = "safe";
    public static final String DANGER = "danger";
    public static final String HARDLINE = "hardline";
    public static final RuleMatch DEFAULT = new RuleMatch(SAFE, "default", "未命中危险模式");

    public int rank() {
        return switch (verdict) {
            case HARDLINE -> 2;
            case DANGER -> 1;
            default -> 0;
        };
    }
}
