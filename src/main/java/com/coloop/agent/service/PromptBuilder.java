package com.coloop.agent.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.coloop.common.Texts;

import lombok.Getter;
import lombok.Setter;

/** Three-tier system prompt: stable → context (project files, memory, skills) → volatile (time, cwd, model). */
@Getter
@Setter
public class PromptBuilder {
    static final String STABLE = """
            You are Coloop, a careful local AI agent running on the user's computer.

            Working rules:
            - Prefer doing the work with the available tools over guessing; read before you write.
            - Keep replies concise and direct. Show results, not process narration.
            - Never claim a command or file change succeeded unless the tool output says so.
            - If a tool fails, read the error and adapt; do not repeat the same failing call blindly.
            - Ask the user with `clarify` only when the answer genuinely blocks progress.
            """;
    static final List<String> CONTEXT_FILES = List.of("AGENTS.md", "CLAUDE.md", ".coloop.md");

    public record Built(Map<String, String> tiers, String text, Map<String, String> hashes) {
    }

    private Path workspace;
    private String agentName = "main";
    private String sessionId = "";
    private String model = "";
    private String extraContext;
    private String memoryBlock = "";
    private String skillsBlock = "";

    public PromptBuilder(Path workspace) {
        this.workspace = workspace;
    }

    public PromptBuilder copy() {
        PromptBuilder p = new PromptBuilder(workspace);
        p.agentName = agentName;
        p.extraContext = extraContext;
        return p;
    }

    public Built build() {
        String context = contextTier();
        String vol = volatileTier();
        Map<String, String> tiers = new LinkedHashMap<>();
        tiers.put("stable", STABLE);
        tiers.put("context", context);
        tiers.put("volatile", vol);
        List<String> parts = new ArrayList<>();
        tiers.values().stream().filter(t -> !t.isEmpty()).forEach(parts::add);
        Map<String, String> hashes = new LinkedHashMap<>();
        tiers.forEach((k, v) -> hashes.put(k, Texts.sha256Short(v)));
        return new Built(tiers, String.join("\n\n", parts), hashes);
    }

    private String contextTier() {
        List<String> parts = new ArrayList<>();
        Path ws = workspace != null ? workspace : Path.of("");
        for (String name : CONTEXT_FILES) {
            Path f = ws.resolve(name);
            if (Files.isRegularFile(f)) {
                try {
                    String content = Files.readString(f, StandardCharsets.UTF_8).strip();
                    if (!content.isEmpty()) {
                        parts.add("# Project instructions (" + name + ")\n" + Texts.truncate(content, 12_000));
                    }
                } catch (IOException ignored) {
                    // unreadable project file: skipped
                }
            }
        }
        for (String block : new String[]{extraContext, memoryBlock, skillsBlock}) {
            if (block != null && !block.isBlank()) {
                parts.add(block.strip());
            }
        }
        return String.join("\n\n", parts);
    }

    private String volatileTier() {
        Path ws = (workspace != null ? workspace : Path.of("")).toAbsolutePath().normalize();
        List<String> lines = new ArrayList<>(List.of("Agent: " + agentName,
                "Current time: " + ZonedDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm z")),
                "Working directory: " + ws));
        if (model != null && !model.isEmpty()) {
            lines.add("Model: " + model);
        }
        if (sessionId != null && !sessionId.isEmpty()) {
            lines.add("Session: " + sessionId);
        }
        return String.join("\n", lines);
    }
}
