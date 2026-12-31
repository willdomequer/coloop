package com.coloop.session.model;

import java.util.List;

import lombok.Builder;
import lombok.Value;

/** Parameters of the transcript search mapper: FTS MATCH expression + LIKE patterns for short terms. */
@Value
@Builder
public class SearchQuery {
    String match;
    List<String> likes;
    String sessionId;
    String excludeRunId;
    String excludeSessionId;
    int limit;
}
