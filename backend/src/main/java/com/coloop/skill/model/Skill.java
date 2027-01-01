package com.coloop.skill.model;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import lombok.Builder;
import lombok.Data;

/** 包含 SKILL.md（frontmatter + 说明）的目录。只有 name + description 会进入提示词。 */
@Data
@Builder
public class Skill {
    private String name;
    private String description;
    /** 技能目录（内置技能则为 classpath 位置） */
    private Path path;
    /** 来源：workspace | personal | learned | builtin | plugin */
    private String source;
    private String version;
    @Builder.Default
    private List<String> requiresTools = new ArrayList<>();
    @Builder.Default
    private List<String> triggers = new ArrayList<>();
    @Builder.Default
    private boolean available = true;
    @Builder.Default
    private List<String> missingTools = new ArrayList<>();
    /** 从 classpath 加载的内置技能的完整 SKILL.md 文本 */
    private String inlineBody;

    public String body() {
        if (inlineBody != null) {
            return inlineBody;
        }
        try {
            return Files.readString(path.resolve("SKILL.md"), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    public List<String> files() {
        List<String> out = new ArrayList<>();
        if (inlineBody != null || path == null || !Files.isDirectory(path)) {
            return out;
        }
        try (Stream<Path> s = Files.walk(path)) {
            s.filter(Files::isRegularFile).sorted().forEach(p -> {
                Path rel = path.relativize(p);
                boolean hidden = false;
                for (Path part : rel) {
                    hidden |= part.toString().startsWith(".");
                }
                if (!hidden && !rel.toString().equals("SKILL.md") && out.size() < 50) {
                    out.add(rel.toString());
                }
            });
        } catch (IOException ignored) {
            // 不可读：不列出附带文件
        }
        return out;
    }
}
