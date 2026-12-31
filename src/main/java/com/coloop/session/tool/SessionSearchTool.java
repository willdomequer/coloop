package com.coloop.session.tool;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

import com.coloop.session.model.SearchHit;
import com.coloop.session.service.SessionService;
import com.coloop.tool.core.Capability;
import com.coloop.tool.core.Param;
import com.coloop.tool.core.Tool;
import com.coloop.tool.core.ToolContext;
import com.coloop.tool.core.ToolSpec;

import lombok.Data;

/** session_search: past conversations, including turns compacted away. */
public final class SessionSearchTool implements Tool<SessionSearchTool.Args> {
    @Data
    public static class Args {
        @Param(value = "keywords; all must appear (space-separated)", required = true)
        private String query;
        @Param(allowed = {"all", "current", "others"})
        private String scope = "all";
        @Param(min = 1, max = 30)
        private int limit = 8;
    }

    public ToolSpec spec() {
        return ToolSpec.builder().name("session_search").argsType(Args.class).capability(Capability.AGENT)
                .parallelSafe(true)
                .description("Search past conversations (all saved sessions, including turns compacted away). "
                        + "Use when the user refers to something discussed earlier.").build();
    }

    public String call(ToolContext ctx, Args a) {
        SessionService store = ctx.services().get(SessionService.class);
        if (store == null) {
            return "error: session storage is disabled";
        }
        String sid = ctx.getSessionId();
        List<SearchHit> hits = store.search(a.getQuery(), a.getLimit(), "current".equals(a.getScope()) ? sid : null,
                ctx.getRunId() == null || ctx.getRunId().isEmpty() ? null : ctx.getRunId(), // the question itself is not a result
                "others".equals(a.getScope()) ? sid : null);
        if (hits.isEmpty()) {
            return "no past messages match '" + a.getQuery() + "'";
        }
        List<String> lines = new ArrayList<>(List.of("(matches are highlighted with « »; they are not part of the text)"));
        for (SearchHit h : hits) {
            String here = h.sessionId().equals(sid) ? " (this session)" : "";
            String title = h.title().substring(0, Math.min(30, h.title().length()));
            lines.add("[" + local(h.createdAt()) + " · session " + h.sessionId().substring(0, Math.min(8, h.sessionId().length()))
                    + here + " 「" + title + "」 · " + h.role() + "] " + h.snippet());
        }
        return String.join("\n", lines);
    }

    static String local(String iso) {
        try {
            return OffsetDateTime.parse(iso).atZoneSameInstant(ZoneId.systemDefault())
                    .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
        } catch (RuntimeException e) {
            return iso;
        }
    }
}
