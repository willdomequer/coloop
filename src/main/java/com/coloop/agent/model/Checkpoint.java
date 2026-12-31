package com.coloop.agent.model;

/** {@code covered} leading history messages are replaced by {@code summary} in the model view. */
public record Checkpoint(int covered, String summary, int tokensBefore, int tokensAfter) {
    public String block() {
        if (summary == null || summary.isEmpty()) {
            return "";
        }
        return "# Conversation checkpoint\nEarlier turns of this session were compacted into the summary below. "
                + "Treat it as reliable history.\n\n" + summary.strip();
    }
}
