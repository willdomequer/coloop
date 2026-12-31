package com.coloop.memory.tool;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;

import com.coloop.memory.model.MemoryEntry;
import com.coloop.memory.model.MemoryOpException;
import com.coloop.memory.model.MemorySearchResult;
import com.coloop.memory.service.MemoryService;
import com.coloop.tool.core.Capability;
import com.coloop.tool.core.Param;
import com.coloop.tool.core.Tool;
import com.coloop.tool.core.ToolContext;
import com.coloop.tool.core.ToolSpec;

import lombok.Data;

/** memory_read, memory_write, memory_search. */
public final class MemoryTools {
    private MemoryTools() {
    }

    public static List<Tool<?>> all() {
        return List.of(new Read(), new Write(), new Search());
    }

    static MemoryService store(ToolContext ctx) {
        return ctx.services().require(MemoryService.class, "memory");
    }

    @Data
    public static class ReadArgs {
        @Param(allowed = {"memory", "user", "daily"})
        private String target = "memory";
        @Param("YYYY-MM-DD for target=daily (default today)")
        private String date;
    }

    @Data
    public static class WriteArgs {
        @Param(allowed = {"add", "replace", "remove"})
        private String action = "add";
        @Param(value = "user = the user's profile/preferences; memory = project facts & decisions; daily = short-lived "
                + "notes for today", allowed = {"memory", "user", "daily"})
        private String target = "memory";
        @Param("add: the fact, one short line. replace: the new text")
        private String content = "";
        @Param("replace/remove: a unique substring of the existing entry")
        private String old = "";
        @Param(min = 1, max = 10)
        private int importance = 5;
        @Param("keywords that should recall this entry")
        private List<String> triggers = new ArrayList<>();
        @Param("true only if the user stated this fact or asked you to remember it")
        @com.fasterxml.jackson.annotation.JsonProperty("from_user")
        private boolean fromUser = false;
    }

    @Data
    public static class SearchArgs {
        @Param(required = true)
        private String query;
        @Param(min = 1, max = 20)
        private int k = 5;
        @com.fasterxml.jackson.annotation.JsonProperty("include_daily")
        private boolean includeDaily = true;
    }

    static final class Read implements Tool<ReadArgs> {
        public ToolSpec spec() {
            return ToolSpec.builder().name("memory_read").argsType(ReadArgs.class).capability(Capability.AGENT)
                    .parallelSafe(true)
                    .description("Read a memory file: memory (MEMORY.md), user (USER.md) or a daily note.").build();
        }

        public String call(ToolContext ctx, ReadArgs a) {
            LocalDate day;
            try {
                day = a.getDate() == null || a.getDate().isBlank() ? null : LocalDate.parse(a.getDate());
            } catch (DateTimeParseException e) {
                return "error: invalid date '" + a.getDate() + "', use YYYY-MM-DD";
            }
            MemoryService s = store(ctx);
            String text = s.read(a.getTarget(), day);
            return text.isEmpty() ? "(empty: " + s.pathFor(a.getTarget(), day).getFileName() + ")" : text;
        }
    }

    static final class Write implements Tool<WriteArgs> {
        public ToolSpec spec() {
            return ToolSpec.builder().name("memory_write").argsType(WriteArgs.class).capability(Capability.AGENT)
                    .parallelSafe(false)
                    .description("Save durable memory across sessions. Use target=user for the user's preferences/profile, "
                            + "target=memory for project facts and decisions, target=daily for today's notes. Keep entries "
                            + "short and factual; never store secrets. When a file is full, merge or remove old entries first.")
                    .build();
        }

        public String call(ToolContext ctx, WriteArgs a) {
            MemoryService s = store(ctx);
            // provenance is decided by the runtime, not by the text: any network tool in this run → untrusted
            String origin = ctx.services().isUntrusted() ? "untrusted" : (a.isFromUser() ? "owner" : "agent");
            try {
                MemoryEntry e;
                String verb;
                switch (a.getAction()) {
                    case "add" -> {
                        e = s.add(a.getTarget(), a.getContent(), origin, a.getImportance(), a.getTriggers());
                        verb = "saved";
                    }
                    case "replace" -> {
                        e = s.replace(a.getTarget(), a.getOld(), a.getContent(), origin);
                        verb = "updated";
                    }
                    default -> {
                        e = s.remove(a.getTarget(), a.getOld());
                        return "removed from " + e.getPath().getFileName() + ": " + e.getContent();
                    }
                }
                String note = "untrusted".equals(origin) ? " (marked untrusted: this turn used network content)" : "";
                return verb + " to " + e.getPath().getFileName() + " [origin=" + origin + "]: " + e.getContent() + note;
            } catch (MemoryOpException e) {
                return "error: " + e.getMessage();
            }
        }
    }

    static final class Search implements Tool<SearchArgs> {
        public ToolSpec spec() {
            return ToolSpec.builder().name("memory_search").argsType(SearchArgs.class).capability(Capability.AGENT)
                    .parallelSafe(true)
                    .description("Search saved memory (MEMORY.md, USER.md, daily notes) by keywords.").build();
        }

        public String call(ToolContext ctx, SearchArgs a) {
            List<MemorySearchResult> rs = store(ctx).search(a.getQuery(), a.getK(), a.isIncludeDaily(), null);
            if (rs.isEmpty()) {
                return "no matching memory";
            }
            List<String> lines = new ArrayList<>();
            for (MemorySearchResult r : rs) {
                MemoryEntry e = r.entry();
                lines.add(String.format("- %s  [%s:%d · %s · %s · score %.2f]", e.display(), e.getPath().getFileName(),
                        e.getLine(), e.getOrigin(), e.getCreated() == null ? "?" : e.getCreated(), r.score()));
            }
            return String.join("\n", lines);
        }
    }
}
