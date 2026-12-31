package com.coloop.session.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** {@code sessions} 表的行（附带派生的消息数）。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SessionEntity {
    private String id;
    @Builder.Default
    private String agentId = "main";
    @Builder.Default
    private String key = "cli";
    @Builder.Default
    private String kind = "main";
    private String workspace;
    private String title;
    private String modelOverride;
    private String createdAt;
    private String updatedAt;
    private String archivedAt;
    private int messageCount;
}
