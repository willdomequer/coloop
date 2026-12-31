package com.coloop.tool.builtin;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import com.coloop.agent.model.UsageMeter;
import com.coloop.tool.core.Capability;
import com.coloop.tool.core.Param;
import com.coloop.tool.core.Tool;
import com.coloop.tool.core.ToolContext;
import com.coloop.tool.core.ToolSpec;

import lombok.Data;

/** read_file, write_file, edit_file — always confined to the workspace. */
public final class FileTools {
    private FileTools() {
    }

    public static List<Tool<?>> all() {
        return List.of(new ReadFile(), new WriteFile(), new EditFile());
    }

    static String readText(Path p) throws IOException {
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }

    static void track(ToolContext ctx, String oldText, String newText) {
        UsageMeter meter = ctx.services().get(UsageMeter.class);
        if (meter != null) {
            long[] c = LineDiff.count(oldText, newText);
            meter.addCodeChanges(c[0], c[1]);
        }
    }

    @Data
    public static class ReadArgs {
        @Param(value = "path relative to the workspace", required = true)
        private String path;
        @Param("0-based line to start from")
        private int offset = 0;
        @Param("max lines to return")
        private int limit = 2000;
    }

    @Data
    public static class WriteArgs {
        @Param(required = true)
        private String path;
        @Param(required = true)
        private String content;
    }

    @Data
    public static class EditArgs {
        @Param(required = true)
        private String path;
        @Param(value = "exact text to replace (first occurrence)", required = true)
        private String old;
        @Param(value = "replacement text", required = true)
        @com.fasterxml.jackson.annotation.JsonProperty("new")
        private String replacement;
    }

    static final class ReadFile implements Tool<ReadArgs> {
        public ToolSpec spec() {
            return ToolSpec.builder().name("read_file").argsType(ReadArgs.class).capability(Capability.READ)
                    .description("Read a text file inside the workspace (1-indexed lines, optional offset/limit).").build();
        }

        public String call(ToolContext ctx, ReadArgs a) throws IOException {
            Path p = Workspace.resolve(ctx, a.getPath());
            if (p == null) {
                return "error: path outside workspace: " + a.getPath();
            }
            if (!Files.isRegularFile(p)) {
                return "error: file not found: " + a.getPath();
            }
            List<String> lines = readText(p).lines().toList();
            int start = Math.max(0, a.getOffset());
            int end = Math.min(lines.size(), start + Math.max(1, a.getLimit()));
            StringBuilder sb = new StringBuilder();
            for (int i = start; i < end; i++) {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(String.format("%5d  %s", i + 1, lines.get(i)));
            }
            if (end < lines.size()) {
                sb.append("\n… (").append(lines.size() - end).append(" more lines)");
            }
            return sb.toString();
        }
    }

    static final class WriteFile implements Tool<WriteArgs> {
        public ToolSpec spec() {
            return ToolSpec.builder().name("write_file").argsType(WriteArgs.class).capability(Capability.WRITE)
                    .description("Write text to a file inside the workspace (creates parent dirs).").build();
        }

        public String call(ToolContext ctx, WriteArgs a) throws IOException {
            Path p = Workspace.resolve(ctx, a.getPath());
            if (p == null) {
                return "error: path outside workspace: " + a.getPath();
            }
            Files.createDirectories(p.getParent());
            String old = Files.isRegularFile(p) ? readText(p) : "";
            Files.writeString(p, a.getContent());
            track(ctx, old, a.getContent());
            return "wrote " + a.getContent().length() + " chars to " + a.getPath();
        }
    }

    static final class EditFile implements Tool<EditArgs> {
        public ToolSpec spec() {
            return ToolSpec.builder().name("edit_file").argsType(EditArgs.class).capability(Capability.WRITE)
                    .description("Replace the first occurrence of `old` with `new` in a workspace file.").build();
        }

        public String call(ToolContext ctx, EditArgs a) throws IOException {
            Path p = Workspace.resolve(ctx, a.getPath());
            if (p == null) {
                return "error: path outside workspace: " + a.getPath();
            }
            if (!Files.exists(p)) {
                return "error: file not found: " + a.getPath();
            }
            String text = readText(p);
            int i = text.indexOf(a.getOld());
            if (i < 0) {
                return "error: old text not found in " + a.getPath();
            }
            Files.writeString(p, text.substring(0, i) + a.getReplacement() + text.substring(i + a.getOld().length()));
            track(ctx, a.getOld(), a.getReplacement());
            return "edited " + a.getPath();
        }
    }
}
