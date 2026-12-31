package com.coloop.agent.event;

import java.util.Map;

/** Events emitted by the agent loop and consumed by the CLI, gateway and channels. */
public sealed interface RunEvent {
    String runId();

    String kind();

    record RunStarted(String runId, String sessionId) implements RunEvent {
        public String kind() {
            return "run_started";
        }
    }

    record MessageDelta(String runId, String text) implements RunEvent {
        public String kind() {
            return "message_delta";
        }
    }

    record ReasoningDelta(String runId, String text) implements RunEvent {
        public String kind() {
            return "reasoning_delta";
        }
    }

    record ToolStarted(String runId, String callId, String name, String argsSummary) implements RunEvent {
        public String kind() {
            return "tool_started";
        }
    }

    record ToolFinished(String runId, String callId, boolean ok, String resultPreview, long durationMs)
            implements RunEvent {
        public String kind() {
            return "tool_finished";
        }
    }

    record ContextCompacted(String runId, int beforeTokens, int afterTokens) implements RunEvent {
        public String kind() {
            return "context_compacted";
        }
    }

    /** A message sent while the run was active was injected at a safe point (gateway {@code steer} mode). */
    record SteerApplied(String runId, String text) implements RunEvent {
        public String kind() {
            return "steer_applied";
        }
    }

    /** An event of a delegated child run, re-emitted by the parent while its tool executes. */
    record SubagentEvent(String runId, RunEvent event, Map<String, Object> meta) implements RunEvent {
        public String kind() {
            return "subagent_event";
        }
    }

    record RunFinished(String runId, String text, Map<String, Object> usage) implements RunEvent {
        public String kind() {
            return "run_finished";
        }
    }

    record RunFailed(String runId, String error, boolean retryable) implements RunEvent {
        public String kind() {
            return "run_failed";
        }
    }

    record RunAborted(String runId, String reason) implements RunEvent {
        public String kind() {
            return "run_aborted";
        }
    }

    static boolean isTerminal(RunEvent ev) {
        return ev instanceof RunFinished || ev instanceof RunFailed || ev instanceof RunAborted;
    }
}
