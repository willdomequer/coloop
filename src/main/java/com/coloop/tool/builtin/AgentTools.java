package com.coloop.tool.builtin;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.coloop.tool.core.Capability;
import com.coloop.tool.core.ClarifyHandler;
import com.coloop.tool.core.Param;
import com.coloop.tool.core.Tool;
import com.coloop.tool.core.ToolContext;
import com.coloop.tool.core.ToolSpec;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** todo (task checklist kept on the session) and clarify (ask the user). */
public final class AgentTools {
    public static final Map<String, String> TODO_MARKS = Map.of("pending", "☐", "in_progress", "◐", "completed", "☑");

    private AgentTools() {
    }

    public static List<Tool<?>> all() {
        return List.of(new TodoTool(), new ClarifyTool());
    }

    /** Holder of a session's todo list (implemented by the agent's run context). */
    public interface TodoHolder {
        List<TodoItem> getTodos();

        void setTodos(List<TodoItem> todos);
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TodoItem {
        @Param(required = true)
        private String content;
        @Param(allowed = {"pending", "in_progress", "completed"})
        private String status = "pending";
    }

    @Data
    public static class TodoArgs {
        @Param("the complete new list (replaces the old one); omit to just read the list")
        private List<TodoItem> items;
    }

    @Data
    public static class ClarifyArgs {
        @Param(required = true)
        private String question;
        @Param("optional choices; the user may also answer freely")
        private List<String> options = new ArrayList<>();
    }

    public static String renderTodos(List<TodoItem> items) {
        if (items == null || items.isEmpty()) {
            return "(todo list is empty)";
        }
        long done = items.stream().filter(i -> "completed".equals(i.getStatus())).count();
        StringBuilder sb = new StringBuilder();
        for (TodoItem i : items) {
            sb.append(TODO_MARKS.getOrDefault(i.getStatus(), "☐")).append(' ').append(i.getContent()).append('\n');
        }
        return sb.append('(').append(done).append('/').append(items.size()).append(" done)").toString();
    }

    static final class TodoTool implements Tool<TodoArgs> {
        public ToolSpec spec() {
            return ToolSpec.builder().name("todo").argsType(TodoArgs.class).capability(Capability.AGENT)
                    .parallelSafe(false)
                    .description("Maintain a short task checklist for multi-step work: pass the full list with statuses "
                            + "(pending / in_progress / completed). Keep exactly one item in_progress while working.")
                    .build();
        }

        public String call(ToolContext ctx, TodoArgs a) {
            TodoHolder rc = ctx.services().get(TodoHolder.class);
            if (rc == null) {
                return "error: no session context";
            }
            if (a.getItems() != null) {
                for (TodoItem i : a.getItems()) {
                    if (!TODO_MARKS.containsKey(i.getStatus())) {
                        return "error: invalid status " + i.getStatus();
                    }
                }
                rc.setTodos(new ArrayList<>(a.getItems().stream().filter(i -> i.getContent() != null
                        && !i.getContent().isBlank()).toList()));
            }
            return renderTodos(rc.getTodos());
        }
    }

    static final class ClarifyTool implements Tool<ClarifyArgs> {
        public ToolSpec spec() {
            return ToolSpec.builder().name("clarify").argsType(ClarifyArgs.class).capability(Capability.AGENT)
                    .interactive(true).timeoutS(3600)
                    .description("Ask the user a question and wait for the answer. Use only when the answer genuinely "
                            + "blocks progress and cannot be found with other tools.").build();
        }

        public String call(ToolContext ctx, ClarifyArgs a) {
            ClarifyHandler ask = ctx.services().get(ClarifyHandler.class);
            String answer = ask != null ? ask.ask(a.getQuestion(), a.getOptions()) : null;
            if (answer == null || answer.isBlank()) {
                return "The user is not available to answer (non-interactive run or no reply). "
                        + "Proceed with the most reasonable assumption and state it explicitly.";
            }
            return "User answered: " + answer;
        }
    }
}
