package com.coloop.memory.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.coloop.memory.model.MemoryEntry;
import com.coloop.memory.model.MemoryOpException;
import com.coloop.memory.model.MemorySearchResult;

import lombok.Getter;

/** 基于文件的记忆：MEMORY.md（知识）、USER.md（用户画像）、daily/YYYY-MM-DD.md（笔记）。 */
public class MemoryService {
    public static final List<String> ORIGINS = List.of("owner", "agent", "untrusted");
    static final Map<String, String> CORE_FILES = new LinkedHashMap<>();
    static final Map<String, String> HEADERS = Map.of(
            "memory", "# MEMORY — 长期知识（项目事实、决定、环境信息）\n\n",
            "user", "# USER — 用户画像与偏好\n\n");
    static final double HALF_LIFE_DAYS = 30.0;
    private static final Pattern META = Pattern.compile("<!--\\s*([a-z_]+)\\s*:\\s*(.*?)\\s*-->");
    private static final Pattern COMMENT = Pattern.compile("<!--.*?-->");
    private static final Pattern CJK = Pattern.compile("[\\u2e80-\\u9fff\\uf900-\\ufaff]+");
    private static final Pattern WORD = Pattern.compile("[a-z0-9_][a-z0-9_.\\-]*");

    static {
        CORE_FILES.put("memory", "MEMORY.md");
        CORE_FILES.put("user", "USER.md");
    }

    @Getter
    private final Path root;
    private final Map<String, Integer> limits;
    private final Map<Path, Map.Entry<Long, List<MemoryEntry>>> cache = new ConcurrentHashMap<>();

    public MemoryService(Path root, int memoryChars, int userChars) {
        this.root = root;
        this.limits = Map.of("memory", memoryChars, "user", userChars);
    }

    // ---------------------------------------------------------------- 解析
    /** 单行，且不含 HTML 注释标记（防止文本夹带元数据）。 */
    public static String cleanText(String text) {
        String t = COMMENT.matcher(text).replaceAll("").replace("<!--", "").replace("-->", "");
        return String.join(" ", t.trim().split("\\s+")).strip();
    }

    /** 小写 ASCII 单词 + CJK 二元组（单字连续段则取单字）。 */
    public static List<String> tokenize(String text) {
        String low = text.toLowerCase();
        List<String> tokens = new ArrayList<>();
        Matcher w = WORD.matcher(CJK.matcher(low).replaceAll(" "));
        while (w.find()) {
            tokens.add(w.group());
        }
        Matcher c = CJK.matcher(low);
        while (c.find()) {
            String run = c.group();
            int[] cps = run.codePoints().toArray();
            if (cps.length == 1) {
                tokens.add(run);
            } else {
                for (int i = 0; i + 1 < cps.length; i++) {
                    tokens.add(new String(cps, i, 2));
                }
            }
        }
        return tokens;
    }

    /** 条目行的 (content, meta)；标题行、空行和仅含注释的行返回 null。 */
    static Map.Entry<String, Map<String, String>> parseLine(String line) {
        String raw = line.strip();
        if (raw.isEmpty() || raw.startsWith("#")) {
            return null;
        }
        Map<String, String> meta = new HashMap<>();
        Matcher m = META.matcher(raw);
        while (m.find()) {
            meta.put(m.group(1).toLowerCase(), m.group(2));
        }
        String body = cleanText(raw);
        if (body.startsWith("- ") || body.startsWith("* ")) {
            body = body.substring(2).strip();
        } else if (body.equals("-") || body.equals("*")) {
            return null;
        }
        return body.isEmpty() ? null : Map.entry(body, meta);
    }

    // ---------------------------------------------------------------- 路径
    public Path pathFor(String target, LocalDate day) {
        if (CORE_FILES.containsKey(target)) {
            return root.resolve(CORE_FILES.get(target));
        }
        if ("daily".equals(target)) {
            return root.resolve("daily").resolve((day != null ? day : LocalDate.now()) + ".md");
        }
        throw new MemoryOpException("unknown memory target '" + target + "' (use memory, user or daily)");
    }

    /** 已存在的 (target, file) 对：先 USER/MEMORY，再按日期从新到旧排列每日笔记。 */
    public List<Map.Entry<String, Path>> files() {
        List<Map.Entry<String, Path>> out = new ArrayList<>();
        CORE_FILES.forEach((t, name) -> out.add(Map.entry(t, root.resolve(name))));
        Path daily = root.resolve("daily");
        if (Files.isDirectory(daily)) {
            try (Stream<Path> s = Files.list(daily)) {
                s.filter(p -> p.toString().endsWith(".md")).sorted(Comparator.reverseOrder())
                        .forEach(p -> out.add(Map.entry("daily", p)));
            } catch (IOException ignored) {
                // 目录不可读：视为没有每日笔记
            }
        }
        return out.stream().filter(e -> Files.isRegularFile(e.getValue())).toList();
    }

    // ---------------------------------------------------------------- 读取
    public List<MemoryEntry> entries(String target) {
        List<MemoryEntry> out = new ArrayList<>();
        for (var f : files()) {
            if (target == null || target.equals(f.getKey())) {
                out.addAll(entriesOf(f.getKey(), f.getValue()));
            }
        }
        return out;
    }

    List<MemoryEntry> entriesOf(String target, Path path) {
        long mtime;
        try {
            mtime = Files.getLastModifiedTime(path).toMillis();
        } catch (IOException e) {
            return List.of();
        }
        var cached = cache.get(path);
        if (cached != null && cached.getKey() == mtime) {
            return cached.getValue();
        }
        LocalDate day = "daily".equals(target) ? parseDate(path.getFileName().toString().replace(".md", "")) : null;
        List<MemoryEntry> out = new ArrayList<>();
        List<String> lines = readLines(path);
        for (int i = 0; i < lines.size(); i++) {
            var parsed = parseLine(lines.get(i));
            if (parsed == null) {
                continue;
            }
            Map<String, String> meta = parsed.getValue();
            String origin = meta.getOrDefault("origin", "owner");
            List<String> triggers = new ArrayList<>();
            for (String t : meta.getOrDefault("trigger", "").split(",")) {
                if (!t.isBlank()) {
                    triggers.add(t.strip());
                }
            }
            LocalDate created = parseDate(meta.get("created"));
            out.add(MemoryEntry.builder().target(target).path(path).line(i + 1).content(parsed.getKey())
                    .origin(ORIGINS.contains(origin) ? origin : "untrusted").importance(clamp(meta.get("importance"), 5))
                    .triggers(triggers).created(created != null ? created : day).build());
        }
        cache.put(path, Map.entry(mtime, out));
        return out;
    }

    public String read(String target, LocalDate day) {
        Path p = pathFor(target, day);
        return Files.isRegularFile(p) ? String.join("\n", readLines(p)) : "";
    }

    /** 为系统提示词渲染的 MEMORY.md + USER.md（去除元数据，应用长度限制）。 */
    public String coreBlock() {
        List<String> parts = new ArrayList<>();
        for (String[] t : new String[][]{{"user", "USER.md — user profile & preferences"},
                {"memory", "MEMORY.md — long-term knowledge"}}) {
            List<MemoryEntry> es = entries(t[0]);
            if (es.isEmpty()) {
                continue;
            }
            int limit = limits.get(t[0]);
            List<String> lines = new ArrayList<>();
            int used = 0;
            for (MemoryEntry e : es) {
                String text = "- " + e.display();
                if (used + text.length() > limit) {
                    lines.add("- …（已截断；用 memory_read 查看全文）");
                    break;
                }
                lines.add(text);
                used += text.length() + 1;
            }
            parts.add("## " + t[1] + "\n" + String.join("\n", lines));
        }
        return String.join("\n\n", parts);
    }

    // ---------------------------------------------------------------- 写入
    public synchronized MemoryEntry add(String target, String content, String origin, int importance,
                                        List<String> triggers) {
        String text = cleanText(content);
        if (text.isEmpty()) {
            throw new MemoryOpException("empty memory content");
        }
        Path path = pathFor(target, null);
        List<MemoryEntry> existing = CORE_FILES.containsKey(target) ? entries(target) : entriesOf(target, path);
        if (existing.stream().anyMatch(e -> e.getContent().equals(text))) {
            throw new MemoryOpException("already in " + path.getFileName() + ": " + text);
        }
        List<String> trig = new ArrayList<>();
        for (String t : triggers == null ? List.<String>of() : triggers) {
            String c = cleanText(t).replace(",", " ");
            if (!c.isEmpty() && trig.size() < 8) {
                trig.add(c);
            }
        }
        MemoryEntry entry = MemoryEntry.builder().target(target).path(path).content(text)
                .origin(ORIGINS.contains(origin) ? origin : "untrusted").importance(Math.max(1, Math.min(10, importance)))
                .triggers(trig).created(LocalDate.now()).build();
        String current = Files.isRegularFile(path) ? String.join("\n", readLines(path)) : "";
        if (current.isEmpty()) {
            current = HEADERS.getOrDefault(target, "# " + path.getFileName().toString().replace(".md", "") + "\n\n");
        }
        String updated = current.replaceAll("\n+$", "") + "\n" + entry.render() + "\n";
        checkLimit(target, updated);
        write(path, updated);
        return entry;
    }

    public synchronized MemoryEntry replace(String target, String old, String content, String origin) {
        MemoryEntry e = findOne(target, old);
        String text = cleanText(content);
        if (text.isEmpty()) {
            throw new MemoryOpException("empty replacement; use action=remove to delete an entry");
        }
        e.setContent(text);
        e.setOrigin(ORIGINS.contains(origin) ? origin : "untrusted");
        e.setCreated(LocalDate.now());
        rewriteLine(target, e, e.render());
        return e;
    }

    public synchronized MemoryEntry remove(String target, String old) {
        MemoryEntry e = findOne(target, old);
        rewriteLine(target, e, null);
        return e;
    }

    /** 从所有文件中删除来源为 {@code origin} 的全部条目；返回删除数量。 */
    public synchronized int forget(String origin) {
        int removed = 0;
        for (var f : files()) {
            List<String> lines = readLines(f.getValue());
            List<String> keep = new ArrayList<>();
            for (String line : lines) {
                var parsed = parseLine(line);
                if (parsed != null && origin.equals(parsed.getValue().getOrDefault("origin", "owner"))) {
                    removed++;
                    continue;
                }
                keep.add(line);
            }
            if (keep.size() != lines.size()) {
                write(f.getValue(), String.join("\n", keep) + "\n");
            }
        }
        return removed;
    }

    private MemoryEntry findOne(String target, String needle) {
        String n = cleanText(needle == null ? "" : needle);
        if (n.isEmpty()) {
            throw new MemoryOpException("`old` must identify the entry to change");
        }
        List<MemoryEntry> matches = entries(target).stream().filter(e -> e.getContent().contains(n)).toList();
        if (matches.isEmpty()) {
            throw new MemoryOpException("no entry in " + target + " contains: " + n);
        }
        if (matches.size() > 1) {
            String shown = String.join("; ", matches.stream().limit(5)
                    .map(m -> m.getContent().substring(0, Math.min(60, m.getContent().length()))).toList());
            throw new MemoryOpException(matches.size() + " entries match, be more specific: " + shown);
        }
        return matches.getFirst();
    }

    private void rewriteLine(String target, MemoryEntry e, String newLine) {
        List<String> lines = new ArrayList<>(readLines(e.getPath()));
        if (newLine == null) {
            lines.remove(e.getLine() - 1);
        } else {
            lines.set(e.getLine() - 1, newLine);
        }
        String text = String.join("\n", lines) + "\n";
        if (newLine != null) {
            checkLimit(target, text);
        }
        write(e.getPath(), text);
    }

    private void checkLimit(String target, String text) {
        Integer limit = limits.get(target);
        if (limit != null && limit > 0 && text.length() > limit) {
            throw new MemoryOpException(CORE_FILES.get(target) + " would exceed its " + limit + "-character limit ("
                    + text.length() + "). Consolidate first: merge related entries with action=replace or delete "
                    + "stale ones with action=remove.");
        }
    }

    private void write(Path path, String text) {
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, text, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new MemoryOpException("cannot write " + path + ": " + e.getMessage());
        }
        cache.remove(path);
    }

    // ---------------------------------------------------------------- 搜索与召回
    /** BM25 相关度 × 时效性（30 天半衰期）× importance/5；untrusted 条目再 × 0.5。 */
    public List<MemorySearchResult> search(String query, int k, boolean includeDaily, LocalDate today) {
        List<MemoryEntry> es = entries(null).stream().filter(e -> includeDaily || !"daily".equals(e.getTarget())).toList();
        Set<String> q = new HashSet<>(tokenize(query));
        if (es.isEmpty() || q.isEmpty()) {
            return List.of();
        }
        List<Map<String, Integer>> docs = new ArrayList<>();
        for (MemoryEntry e : es) {
            Map<String, Integer> tf = new HashMap<>();
            tokenize(e.getContent() + " " + String.join(" ", e.getTriggers())).forEach(t -> tf.merge(t, 1, Integer::sum));
            docs.add(tf);
        }
        int n = docs.size();
        double avgLen = docs.stream().mapToInt(d -> d.values().stream().mapToInt(Integer::intValue).sum()).average().orElse(1);
        avgLen = avgLen == 0 ? 1 : avgLen;
        Map<String, Integer> df = new HashMap<>();
        for (Map<String, Integer> d : docs) {
            d.keySet().stream().filter(q::contains).forEach(t -> df.merge(t, 1, Integer::sum));
        }
        LocalDate now = today != null ? today : LocalDate.now();
        List<MemorySearchResult> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Map<String, Integer> d = docs.get(i);
            int dl = Math.max(1, d.values().stream().mapToInt(Integer::intValue).sum());
            double rel = 0;
            for (String t : q) {
                int tf = d.getOrDefault(t, 0);
                if (tf > 0) {
                    int dft = df.get(t);
                    double idf = Math.log(1 + (n - dft + 0.5) / (dft + 0.5));
                    rel += idf * tf * 2.2 / (tf + 1.2 * (0.25 + 0.75 * dl / avgLen));
                }
            }
            if (rel <= 0) {
                continue;
            }
            MemoryEntry e = es.get(i);
            long age = e.getCreated() == null ? 0 : Math.max(0, ChronoUnit.DAYS.between(e.getCreated(), now));
            double recency = Math.max(0.1, Math.pow(0.5, age / HALF_LIFE_DAYS));
            double score = rel * recency * (e.getImportance() / 5.0) * ("untrusted".equals(e.getOrigin()) ? 0.5 : 1.0);
            out.add(new MemorySearchResult(e, score));
        }
        out.sort(Comparator.comparingDouble(MemorySearchResult::score).reversed());
        return out.subList(0, Math.min(k, out.size()));
    }

    /** 触发词出现在 {@code text} 中的核心条目（ASCII 按单词匹配，CJK 按子串匹配）。 */
    public List<MemoryEntry> triggered(String text, String exclude, int limit) {
        String low = text.toLowerCase();
        List<MemoryEntry> hits = new ArrayList<>();
        List<MemoryEntry> core = new ArrayList<>(entries("user"));
        core.addAll(entries("memory"));
        for (MemoryEntry e : core) {
            if (e.getTriggers().isEmpty() || (exclude != null && !exclude.isEmpty() && exclude.contains(e.getContent()))) {
                continue;
            }
            for (String trig : e.getTriggers()) {
                String t = trig.toLowerCase();
                boolean ok = CJK.matcher(t).find() ? low.contains(t)
                        : Pattern.compile("(?<![a-z0-9_])" + Pattern.quote(t) + "(?![a-z0-9_])").matcher(low).find();
                if (ok) {
                    hits.add(e);
                    break;
                }
            }
        }
        hits.sort(Comparator.comparingInt(MemoryEntry::getImportance).reversed());
        return hits.subList(0, Math.min(limit, hits.size()));
    }

    /** target → origin → 数量 */
    public Map<String, Map<String, Integer>> stats() {
        Map<String, Map<String, Integer>> out = new LinkedHashMap<>();
        for (MemoryEntry e : entries(null)) {
            Map<String, Integer> per = out.computeIfAbsent(e.getTarget(), k -> {
                Map<String, Integer> m = new LinkedHashMap<>();
                ORIGINS.forEach(o -> m.put(o, 0));
                return m;
            });
            per.merge(e.getOrigin(), 1, Integer::sum);
        }
        return out;
    }

    private static List<String> readLines(Path p) {
        try {
            return Files.readAllLines(p, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return List.of();
        }
    }

    private static int clamp(String value, int def) {
        try {
            return Math.max(1, Math.min(10, Integer.parseInt(value.strip())));
        } catch (RuntimeException e) {
            return def;
        }
    }

    private static LocalDate parseDate(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(value.strip().substring(0, Math.min(10, value.strip().length())));
        } catch (RuntimeException e) {
            return null;
        }
    }
}
