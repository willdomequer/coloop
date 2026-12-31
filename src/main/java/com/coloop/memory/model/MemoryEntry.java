package com.coloop.memory.model;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * One Markdown bullet; metadata lives in HTML comments on the same line, e.g.
 * {@code - 用户偏好黑色主题 <!-- origin: owner --> <!-- importance: 7 --> <!-- trigger: 主题 --> <!-- created: 2026-12-26 -->}.
 * Provenance: owner (the user said it), agent (inferred), untrusted (derived from web/tool content).
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class MemoryEntry {
    public static final String UNTRUSTED_LABEL = "（来源：不可信内容）";

    /** memory | user | daily */
    private String target;
    private Path path;
    /** 1-based line in the file */
    private int line;
    private String content;
    @Builder.Default
    private String origin = "owner";
    @Builder.Default
    private int importance = 5;
    @Builder.Default
    private List<String> triggers = new ArrayList<>();
    private LocalDate created;

    public String render() {
        StringBuilder sb = new StringBuilder("- ").append(content).append(" <!-- origin: ").append(origin)
                .append(" --> <!-- importance: ").append(importance).append(" -->");
        if (!triggers.isEmpty()) {
            sb.append(" <!-- trigger: ").append(String.join(", ", triggers)).append(" -->");
        }
        if (created != null) {
            sb.append(" <!-- created: ").append(created).append(" -->");
        }
        return sb.toString();
    }

    /** Entry text as shown to the model. */
    public String display() {
        return content + ("untrusted".equals(origin) ? UNTRUSTED_LABEL : "");
    }
}
