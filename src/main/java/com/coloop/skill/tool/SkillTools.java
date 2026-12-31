package com.coloop.skill.tool;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.stream.Stream;

import com.coloop.skill.model.Skill;
import com.coloop.skill.model.SkillException;
import com.coloop.skill.service.Frontmatter;
import com.coloop.skill.service.SkillService;
import com.coloop.tool.core.Capability;
import com.coloop.tool.core.Param;
import com.coloop.tool.core.Tool;
import com.coloop.tool.core.ToolContext;
import com.coloop.tool.core.ToolSpec;

import lombok.Data;

/** skill_list, skill_view, skill_manage (opt-in workshop). */
public final class SkillTools {
    static final int MAX_VIEW_CHARS = 30_000;

    private SkillTools() {
    }

    public static List<Tool<?>> readTools() {
        return List.of(new ListTool(), new ViewTool());
    }

    public static Tool<?> manageTool() {
        return new ManageTool();
    }

    static SkillService registry(ToolContext ctx) {
        return ctx.services().require(SkillService.class, "skills");
    }

    @Data
    public static class ListArgs {
    }

    @Data
    public static class ViewArgs {
        @Param(required = true)
        private String name;
        @Param("optional file inside the skill directory, e.g. references/api.md")
        private String file;
    }

    @Data
    public static class ManageArgs {
        @Param(required = true, allowed = {"create", "patch", "delete"})
        private String action;
        @Param(required = true)
        private String name;
        @Param("create: the full SKILL.md text including frontmatter")
        private String content = "";
        @Param("patch: exact text to replace in SKILL.md")
        private String old = "";
        @Param("patch: replacement text")
        @com.fasterxml.jackson.annotation.JsonProperty("new")
        private String replacement = "";
    }

    static final class ListTool implements Tool<ListArgs> {
        public ToolSpec spec() {
            return ToolSpec.builder().name("skill_list").argsType(ListArgs.class).capability(Capability.AGENT)
                    .parallelSafe(true).description("List available skills with their source and description.").build();
        }

        public String call(ToolContext ctx, ListArgs a) {
            SkillService reg = registry(ctx);
            if (reg.getSkills().isEmpty()) {
                return "no skills installed";
            }
            List<String> lines = new ArrayList<>();
            for (Skill s : reg.getSkills().values()) {
                String state = s.isAvailable() ? "" : " (unavailable: needs " + String.join(", ", s.getMissingTools()) + ")";
                lines.add("- " + s.getName() + " [" + s.getSource() + "]" + state + ": " + s.getDescription());
            }
            return String.join("\n", lines);
        }
    }

    static final class ViewTool implements Tool<ViewArgs> {
        public ToolSpec spec() {
            return ToolSpec.builder().name("skill_view").argsType(ViewArgs.class).capability(Capability.AGENT)
                    .parallelSafe(true)
                    .description("Read a skill's full instructions (SKILL.md) or one of its bundled files.").build();
        }

        public String call(ToolContext ctx, ViewArgs a) throws IOException {
            SkillService reg = registry(ctx);
            Skill s = reg.get(a.getName());
            if (s == null) {
                return "error: unknown skill '" + a.getName() + "'. Available: "
                        + (reg.getSkills().isEmpty() ? "(none)" : String.join(", ", reg.getSkills().keySet()));
            }
            if (a.getFile() != null && !a.getFile().isBlank()) {
                if (s.getInlineBody() != null) {
                    return "error: no file '" + a.getFile() + "' in skill " + s.getName();
                }
                Path root = s.getPath().toRealPath();
                Path target = root.resolve(a.getFile()).normalize();
                if (!target.startsWith(root)) {
                    return "error: '" + a.getFile() + "' is outside the skill directory";
                }
                if (!Files.isRegularFile(target)) {
                    return "error: no file '" + a.getFile() + "' in skill " + s.getName();
                }
                String text = Files.readString(target);
                return text.substring(0, Math.min(MAX_VIEW_CHARS, text.length()));
            }
            String body = s.body();
            StringBuilder sb = new StringBuilder(body.substring(0, Math.min(MAX_VIEW_CHARS, body.length())));
            sb.append("\n\n---\nSkill directory: ").append(s.getPath()).append('\n');
            List<String> files = s.files();
            if (!files.isEmpty()) {
                sb.append("Bundled files (read with skill_view(name, file=...); run scripts by absolute path):\n");
                files.forEach(f -> sb.append("- ").append(f).append('\n'));
            }
            return sb.toString().stripTrailing();
        }
    }

    static final class ManageTool implements Tool<ManageArgs> {
        public ToolSpec spec() {
            return ToolSpec.builder().name("skill_manage").argsType(ManageArgs.class).capability(Capability.AGENT)
                    .parallelSafe(false)
                    .description("Create, patch or delete a learned skill in skills/learned (versions are kept).").build();
        }

        public String call(ToolContext ctx, ManageArgs a) throws IOException {
            SkillService reg = registry(ctx);
            if (ctx.services().isUntrusted() && !"delete".equals(a.getAction())) {
                return "error: refused — this turn used network content; skills derived from untrusted input "
                        + "could carry injected instructions. Ask the user to confirm in a new message.";
            }
            if (!SkillService.NAME.matcher(a.getName()).matches()) {
                return "error: invalid skill name '" + a.getName() + "' (lowercase letters, digits, - and _)";
            }
            Path target = reg.learnedDir().resolve(a.getName());
            Path md = target.resolve("SKILL.md");
            Skill existing = reg.get(a.getName());
            if (List.of("patch", "delete").contains(a.getAction()) && !Files.isRegularFile(md)) {
                String where = existing != null ? " (it is a " + existing.getSource()
                        + " skill; only learned skills can be changed)" : "";
                return "error: no learned skill '" + a.getName() + "'" + where;
            }
            String text;
            switch (a.getAction()) {
                case "create" -> {
                    if (Files.isRegularFile(md)) {
                        return "error: learned skill '" + a.getName() + "' exists; use action=patch";
                    }
                    text = a.getContent();
                }
                case "patch" -> {
                    String current = Files.readString(md);
                    if (a.getOld().isEmpty() || !current.contains(a.getOld())) {
                        return "error: `old` text not found in SKILL.md";
                    }
                    int i = current.indexOf(a.getOld());
                    text = current.substring(0, i) + a.getReplacement() + current.substring(i + a.getOld().length());
                }
                default -> {
                    snapshot(reg, a.getName(), md);
                    try (Stream<Path> s = Files.walk(target)) {
                        for (Path p : s.sorted(Comparator.reverseOrder()).toList()) {
                            Files.delete(p);
                        }
                    }
                    reg.scan(tools(ctx));
                    return "deleted learned skill " + a.getName() + " (a copy is kept in .history)";
                }
            }
            Frontmatter.Parsed parsed;
            try {
                parsed = Frontmatter.parse(text);
            } catch (SkillException e) {
                return "error: " + e.getMessage();
            }
            Object fmName = parsed.meta().getOrDefault("name", a.getName());
            if (!a.getName().equals(String.valueOf(fmName))) {
                return "error: frontmatter name '" + fmName + "' must equal '" + a.getName() + "'";
            }
            if (String.valueOf(parsed.meta().getOrDefault("description", "")).isBlank() || parsed.body().isEmpty()) {
                return "error: SKILL.md needs a description in the frontmatter and instructions in the body";
            }
            if (Files.isRegularFile(md)) {
                snapshot(reg, a.getName(), md);
            }
            Files.createDirectories(target);
            Files.writeString(md, text.endsWith("\n") ? text : text + "\n");
            reg.scan(tools(ctx));
            Skill shadow = reg.get(a.getName());
            String note = shadow != null && !"learned".equals(shadow.getSource())
                    ? " (note: shadowed by the " + shadow.getSource() + " skill of the same name)" : "";
            return ("create".equals(a.getAction()) ? "created" : "patched") + " skill " + a.getName() + " at " + md + note;
        }

        private static void snapshot(SkillService reg, String name, Path md) throws IOException {
            Path hist = reg.learnedDir().resolve(".history").resolve(name);
            Files.createDirectories(hist);
            String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSSSSS"));
            Files.copy(md, hist.resolve(stamp + ".md"), StandardCopyOption.REPLACE_EXISTING);
        }

        private static java.util.Set<String> tools(ToolContext ctx) {
            List<String> names = ctx.services().getToolNames();
            return names == null || names.isEmpty() ? null : new HashSet<>(names);
        }
    }
}
