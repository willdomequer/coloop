package com.coloop.skill.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import com.coloop.skill.model.Skill;
import com.coloop.skill.model.SkillException;

import lombok.Getter;

/**
 * Skills from several sources; a name found earlier shadows later ones:
 * workspace (&lt;ws&gt;/.coloop/skills, &lt;ws&gt;/skills) → personal (home/skills) → learned (home/skills/learned) →
 * builtin (classpath) → plugin directories. Only the index goes into the prompt (progressive disclosure).
 */
public class SkillService {
    public static final Pattern NAME = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,63}$");

    private final Path workspace;
    private final Path home;
    private final List<Path> extraDirs = new ArrayList<>();
    @Getter
    private Map<String, Skill> skills = new LinkedHashMap<>();
    @Getter
    private List<Skill> shadowed = new ArrayList<>();
    @Getter
    private List<String> errors = new ArrayList<>();

    public SkillService(Path workspace, Path home) {
        this.workspace = workspace;
        this.home = home;
    }

    public void addDir(Path dir) {
        extraDirs.add(dir);
    }

    public Path learnedDir() {
        return home.resolve("skills").resolve("learned");
    }

    static Skill load(Path dir, String text, String source) {
        Frontmatter.Parsed p = Frontmatter.parse(text);
        Object n = p.meta().get("name");
        String name = (n == null || String.valueOf(n).isBlank() ? (dir == null ? "" : dir.getFileName().toString())
                : String.valueOf(n)).strip();
        String desc = String.join(" ", String.valueOf(p.meta().getOrDefault("description", "")).trim().split("\\s+")).strip();
        if (!NAME.matcher(name).matches()) {
            throw new SkillException("invalid skill name '" + name + "' (lowercase letters, digits, - and _)");
        }
        if (desc.isEmpty()) {
            throw new SkillException("skill '" + name + "' has no description");
        }
        return Skill.builder().name(name).description(desc).path(dir).source(source)
                .version(String.valueOf(p.meta().getOrDefault("version", "")))
                .requiresTools(new ArrayList<>(Frontmatter.asList(p.meta().get("requires_tools"))))
                .triggers(new ArrayList<>(Frontmatter.asList(p.meta().get("triggers")))).build();
    }

    public synchronized SkillService scan(Set<String> availableTools) {
        Map<String, Skill> found = new LinkedHashMap<>();
        List<Skill> shadow = new ArrayList<>();
        List<String> errs = new ArrayList<>();
        List<Map.Entry<String, Path>> sources = new ArrayList<>();
        if (workspace != null) {
            sources.add(Map.entry("workspace", workspace.resolve(".coloop").resolve("skills")));
            sources.add(Map.entry("workspace", workspace.resolve("skills")));
        }
        sources.add(Map.entry("personal", home.resolve("skills")));
        sources.add(Map.entry("learned", learnedDir()));
        for (var src : sources) {
            Path root = src.getValue();
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (Stream<Path> s = Files.list(root)) {
                for (Path d : s.sorted().toList()) {
                    if (!Files.isDirectory(d) || !Files.isRegularFile(d.resolve("SKILL.md"))
                            || ("personal".equals(src.getKey()) && d.equals(learnedDir()))) {
                        continue;
                    }
                    try {
                        add(found, shadow, load(d, Files.readString(d.resolve("SKILL.md"), StandardCharsets.UTF_8),
                                src.getKey()), availableTools);
                    } catch (SkillException | IOException e) {
                        errs.add(d + ": " + e.getMessage());
                    }
                }
            } catch (IOException e) {
                errs.add(root + ": " + e.getMessage());
            }
        }
        try {
            for (Resource r : new PathMatchingResourcePatternResolver().getResources("classpath*:skills/*/SKILL.md")) {
                try {
                    String text = r.getContentAsString(StandardCharsets.UTF_8);
                    Skill sk = load(null, text, "builtin");
                    sk.setInlineBody(text);
                    sk.setPath(Path.of("classpath:skills", sk.getName()));
                    add(found, shadow, sk, availableTools);
                } catch (SkillException e) {
                    errs.add(r.getDescription() + ": " + e.getMessage());
                }
            }
        } catch (IOException e) {
            errs.add("builtin skills: " + e.getMessage());
        }
        for (Path root : extraDirs) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (Stream<Path> s = Files.list(root)) {
                for (Path d : s.sorted().filter(x -> Files.isRegularFile(x.resolve("SKILL.md"))).toList()) {
                    try {
                        add(found, shadow, load(d, Files.readString(d.resolve("SKILL.md")), "plugin"), availableTools);
                    } catch (SkillException | IOException e) {
                        errs.add(d + ": " + e.getMessage());
                    }
                }
            } catch (IOException e) {
                errs.add(root + ": " + e.getMessage());
            }
        }
        skills = found;
        shadowed = shadow;
        errors = errs;
        return this;
    }

    private static void add(Map<String, Skill> found, List<Skill> shadow, Skill skill, Set<String> availableTools) {
        if (availableTools != null) {
            skill.setMissingTools(new ArrayList<>(skill.getRequiresTools().stream()
                    .filter(t -> !availableTools.contains(t)).toList()));
            skill.setAvailable(skill.getMissingTools().isEmpty());
        }
        if (found.containsKey(skill.getName())) {
            shadow.add(skill);
        } else {
            found.put(skill.getName(), skill);
        }
    }

    public synchronized Skill get(String name) {
        return skills.get(name);
    }

    public synchronized List<Skill> available() {
        return skills.values().stream().filter(Skill::isAvailable).toList();
    }

    public String indexBlock() {
        List<Skill> list = available();
        if (list.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("# Skills\nReusable instructions for specific tasks. When the user's request "
                + "matches a skill, call skill_view(name) FIRST and follow its instructions; do not guess its contents.");
        list.forEach(s -> sb.append("\n- ").append(s.getName()).append(": ").append(s.getDescription()));
        return sb.toString();
    }
}
