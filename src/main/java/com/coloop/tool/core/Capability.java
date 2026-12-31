package com.coloop.tool.core;

/** What a tool can affect; the permission policy decides per capability. */
public enum Capability {
    READ, WRITE, EXEC, NETWORK, EXTERNAL, /** agent-level state (memory, todo, skills, clarify) */ AGENT;

    public String wire() {
        return name().toLowerCase();
    }
}
