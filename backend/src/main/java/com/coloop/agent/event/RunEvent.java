package com.coloop.agent.event;

import java.util.Map;

/** 由 agent loop 发出、被 CLI、gateway 和各渠道消费的事件。 */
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

    /** 运行期间发来的消息已在安全点注入（gateway {@code steer} 模式）。 */
    record SteerApplied(String runId, String text) implements RunEvent {
        public String kind() {
            return "steer_applied";
        }
    }

    /** 委派子运行产生的事件，在父运行的工具执行期间由父运行转发。 */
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
