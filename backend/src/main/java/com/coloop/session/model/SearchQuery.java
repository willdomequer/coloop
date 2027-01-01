package com.coloop.session.model;

import java.util.List;

import lombok.Builder;
import lombok.Value;

/** 会话记录搜索 mapper 的参数：FTS MATCH 表达式 + 短词使用的 LIKE 模式。 */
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
