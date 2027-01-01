package com.coloop.tool.core;

/** 工具可影响的范围；权限策略按能力逐项决策。 */
public enum Capability {
    READ, WRITE, EXEC, NETWORK, EXTERNAL, /** agent 级状态（memory、todo、skills、clarify） */ AGENT;

    public String wire() {
        return name().toLowerCase();
    }
}
