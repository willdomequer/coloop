package com.coloop.session.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** {@code messages} 表的行：完整的 OpenAI 格式消息保存在 {@code contentJson} 中。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class MessageEntity {
    private Long id;
    private String sessionId;
    private int seq;
    private String role;
    private String contentJson;
    private String toolCallId;
    private String name;
    @Builder.Default
    private String origin = "owner";
    private String runId;
    private String createdAt;
    /** 搜索结果中从 sessions 表关联得到 */
    private String title;
}
