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

/** A directory with a SKILL.md (frontmatter + instructions). Only name + description go into the prompt. */
@Data
@Builder
public class Skill {
    private String name;
    private String description;
    /** the skill directory (or classpath location for builtin skills) */
    private Path path;
    /** workspace | personal | learned | builtin | plugin */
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
    /** full SKILL.md text for builtin skills loaded from the classpath */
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
            // unreadable: no bundled files listed
        }
        return out;
    }
}
