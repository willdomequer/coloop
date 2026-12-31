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
 * 一条 Markdown 列表项；元数据以 HTML 注释形式放在同一行，例如
 * {@code - 用户偏好黑色主题 <!-- origin: owner --> <!-- importance: 7 --> <!-- trigger: 主题 --> <!-- created: 2026-12-26 -->}。
 * 来源：owner（用户亲口所说）、agent（推断得出）、untrusted（源自网页/工具内容）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class MemoryEntry {
    public static final String UNTRUSTED_LABEL = "（来源：不可信内容）";

    /** 目标文件：memory | user | daily */
    private String target;
    private Path path;
    /** 文件中的行号，从 1 开始 */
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

    /** 展示给模型的条目文本。 */
    public String display() {
        return content + ("untrusted".equals(origin) ? UNTRUSTED_LABEL : "");
    }
}
