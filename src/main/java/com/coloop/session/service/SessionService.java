package com.coloop.session.service;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.coloop.common.Json;
import com.coloop.common.Texts;
import com.coloop.session.mapper.CompactionMapper;
import com.coloop.session.mapper.MessageMapper;
import com.coloop.session.mapper.RunMapper;
import com.coloop.session.mapper.SessionMapper;
import com.coloop.session.model.CompactionEntity;
import com.coloop.session.model.MessageEntity;
import com.coloop.session.model.RunEntity;
import com.coloop.session.model.SearchHit;
import com.coloop.session.model.SearchQuery;
import com.coloop.session.model.SessionEntity;
import com.coloop.session.model.UsageTotals;

import lombok.RequiredArgsConstructor;

/** Sessions, transcripts (with full-text index), runs and checkpoints. */
@Service
@RequiredArgsConstructor
public class SessionService {
    private final SessionMapper sessionMapper;
    private final MessageMapper messageMapper;
    private final RunMapper runMapper;
    private final CompactionMapper compactionMapper;

    // ---------------------------------------------------------------- sessions
    @Transactional
    public synchronized void ensureSession(String id, Path workspace, String title, String agentId, String key,
                                           String kind) {
        String ts = Texts.nowIso();
        sessionMapper.insertIgnore(SessionEntity.builder().id(id).agentId(agentId == null ? "main" : agentId)
                .key(key == null ? "cli" : key).kind(kind == null ? "main" : kind)
                .workspace(workspace == null ? null : workspace.toString()).title(title)
                .createdAt(ts).updatedAt(ts).build());
        if (title != null && !title.isEmpty()) {
            sessionMapper.fillTitle(id, title);
        }
    }

    public void ensureSession(String id, Path workspace, String title) {
        ensureSession(id, workspace, title, "main", "cli", "main");
    }

    public SessionEntity get(String id) {
        return sessionMapper.findById(id);
    }

    /** Exact id, or a unique id prefix. */
    public SessionEntity find(String prefix) {
        SessionEntity exact = get(prefix);
        if (exact != null) {
            return exact;
        }
        List<SessionEntity> rows = sessionMapper.findByPrefix(prefix, 2);
        return rows.size() == 1 ? rows.getFirst() : null;
    }

    public List<SessionEntity> listRecent(int limit, Path workspace) {
        return sessionMapper.listRecent(workspace == null ? null : workspace.toString(), limit);
    }

    public SessionEntity latest(Path workspace) {
        List<SessionEntity> rows = listRecent(1, workspace);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public void setModelOverride(String id, String model) {
        sessionMapper.updateModelOverride(id, model);
    }

    @Transactional
    public synchronized void delete(String id) {
        messageMapper.deleteFtsOfSession(id);
        sessionMapper.delete(id);
    }

    // ---------------------------------------------------------------- messages
    /** Append one message; returns its seq (1-based, monotonic within the session). */
    @Transactional
    public synchronized int append(String sessionId, Map<String, Object> msg, String runId) {
        String ts = Texts.nowIso();
        int seq = messageMapper.nextSeq(sessionId);
        MessageEntity row = MessageEntity.builder().sessionId(sessionId).seq(seq)
                .role(String.valueOf(msg.getOrDefault("role", "user"))).contentJson(Json.write(msg))
                .toolCallId(msg.get("tool_call_id") instanceof String s ? s : null)
                .name(msg.get("name") instanceof String s ? s : null).origin("owner").runId(runId).createdAt(ts)
                .build();
        messageMapper.insert(row);
        String text = messageText(msg);
        if (!text.isEmpty()) {
            messageMapper.insertFts(row.getId(), text);
        }
        sessionMapper.touch(sessionId, ts);
        return seq;
    }

    public List<Map<String, Object>> loadMessages(String sessionId) {
        return messageMapper.contentsOf(sessionId).stream().map(Json::readMap).toList();
    }

    /** Plain text used for full-text search (content + tool call names/arguments). */
    public static String messageText(Map<String, Object> msg) {
        List<String> parts = new ArrayList<>();
        Object content = msg.get("content");
        if (content instanceof String s) {
            parts.add(s);
        } else if (content instanceof List<?> blocks) {
            for (Object b : blocks) {
                if (b instanceof Map<?, ?> m && m.get("text") instanceof String t) {
                    parts.add(t);
                }
            }
        }
        if (msg.get("tool_calls") instanceof List<?> calls) {
            for (Object c : calls) {
                if (c instanceof Map<?, ?> tc && tc.get("function") instanceof Map<?, ?> fn) {
                    parts.add(fn.get("name") + " " + fn.get("arguments"));
                }
            }
        }
        return String.join("\n", parts.stream().filter(p -> p != null && !p.isEmpty()).toList());
    }

    /**
     * Full-text search over raw transcripts. Terms are ANDed; 3+ character terms use the trigram index, shorter
     * ones (e.g. two-character Chinese words) fall back to a substring scan.
     */
    public List<SearchHit> search(String query, int limit, String sessionId, String excludeRunId,
                                  String excludeSessionId) {
        List<String> terms = List.of(query.trim().split("\\s+")).stream().filter(t -> !t.isBlank()).toList();
        if (terms.isEmpty()) {
            return List.of();
        }
        List<String> fts = terms.stream().filter(t -> t.codePointCount(0, t.length()) >= 3).toList();
        List<String> likes = terms.stream().filter(t -> t.codePointCount(0, t.length()) < 3)
                .map(t -> "%" + t.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%").toList();
        String match = fts.isEmpty() ? null
                : String.join(" AND ", fts.stream().map(t -> "\"" + t.replace("\"", "\"\"") + "\"").toList());
        List<MessageEntity> rows;
        try {
            rows = messageMapper.search(SearchQuery.builder().match(match).likes(likes).sessionId(sessionId)
                    .excludeRunId(excludeRunId).excludeSessionId(excludeSessionId).limit(limit).build());
        } catch (RuntimeException e) {
            return List.of();
        }
        return rows.stream().map(r -> new SearchHit(r.getSessionId(), r.getSeq(), r.getRole(),
                snippet(messageText(Json.readMap(r.getContentJson())), terms), r.getRunId(), r.getCreatedAt(),
                r.getTitle() == null ? "" : r.getTitle())).toList();
    }

    /** A window of {@code text} around the first matched term, matches wrapped in « ». */
    static String snippet(String text, List<String> terms) {
        String flat = String.join(" ", text.trim().split("\\s+"));
        String low = flat.toLowerCase();
        int pos = terms.stream().mapToInt(t -> low.indexOf(t.toLowerCase())).filter(p -> p >= 0).min().orElse(0);
        int width = 160;
        int start = Math.max(0, pos - width / 3);
        String piece = flat.substring(start, Math.min(flat.length(), start + width));
        for (String t : terms.stream().sorted(Comparator.comparingInt(String::length).reversed()).toList()) {
            Matcher m = Pattern.compile(Pattern.quote(t), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(piece);
            piece = m.replaceAll(r -> "«" + Matcher.quoteReplacement(r.group()) + "»");
        }
        return (start > 0 ? "…" : "") + piece + (start + width < flat.length() ? "…" : "");
    }

    // ---------------------------------------------------------------- runs
    public void startRun(String runId, String sessionId, String model, String promptHash) {
        runMapper.upsertStart(RunEntity.builder().id(runId).sessionId(sessionId).status("running").model(model)
                .promptHash(promptHash).startedAt(Texts.nowIso()).build());
    }

    public void finishRun(String runId, String status, int inputTokens, int outputTokens, int turns, String error) {
        runMapper.finish(RunEntity.builder().id(runId).status(status).inputTokens(inputTokens)
                .outputTokens(outputTokens).turns(turns).error(error).endedAt(Texts.nowIso()).build());
    }

    public UsageTotals usage(String sessionId) {
        return runMapper.usageOf(sessionId);
    }

    // ---------------------------------------------------------------- compactions
    public void addCompaction(String sessionId, int coverageToSeq, String summary, int before, int after) {
        compactionMapper.insert(CompactionEntity.builder().sessionId(sessionId).coverageToSeq(coverageToSeq)
                .summary(summary).tokensBefore(before).tokensAfter(after).createdAt(Texts.nowIso()).build());
    }

    public CompactionEntity latestCompaction(String sessionId) {
        return compactionMapper.latest(sessionId);
    }

    public int compactionCount(String sessionId) {
        return compactionMapper.countOf(sessionId);
    }
}
