package com.coloop.agent.model;

/** 在模型视图中，开头的 {@code covered} 条历史消息被替换为 {@code summary}。 */
public record Checkpoint(int covered, String summary, int tokensBefore, int tokensAfter) {
    public String block() {
        if (summary == null || summary.isEmpty()) {
            return "";
        }
        return "# Conversation checkpoint\nEarlier turns of this session were compacted into the summary below. "
                + "Treat it as reliable history.\n\n" + summary.strip();
    }
}
