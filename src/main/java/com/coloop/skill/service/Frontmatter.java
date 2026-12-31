package com.coloop.skill.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.coloop.skill.model.SkillException;

/** Minimal YAML frontmatter: {@code key: value}, {@code key: [a, b]}, block lists and folded strings. */
public final class Frontmatter {
    public record Parsed(Map<String, Object> meta, String body) {
    }

    private Frontmatter() {
    }

    private static String scalar(String v) {
        String s = v.strip();
        if (s.length() >= 2 && s.charAt(0) == s.charAt(s.length() - 1) && (s.charAt(0) == '"' || s.charAt(0) == '\'')) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }

    public static Parsed parse(String text) {
        if (!text.startsWith("---")) {
            throw new SkillException("SKILL.md must start with a '---' frontmatter block");
        }
        String[] lines = text.split("\n", -1);
        int end = -1;
        for (int i = 1; i < lines.length; i++) {
            if (lines[i].strip().equals("---")) {
                end = i;
                break;
            }
        }
        if (end < 0) {
            throw new SkillException("unterminated frontmatter (missing closing '---')");
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        String key = null;
        for (int i = 1; i < end; i++) {
            String raw = lines[i];
            if (raw.isBlank() || raw.stripLeading().startsWith("#")) {
                continue;
            }
            if ((raw.startsWith(" ") || raw.startsWith("\t")) && key != null) {
                String item = raw.strip();
                if (item.startsWith("- ")) {
                    List<String> cur = meta.get(key) instanceof List<?> l ? new ArrayList<>(l.stream().map(String::valueOf).toList())
                            : new ArrayList<>();
                    cur.add(scalar(item.substring(2)));
                    meta.put(key, cur);
                } else {
                    Object prev = meta.get(key);
                    meta.put(key, ((prev instanceof String s ? s : "") + " " + item).strip());
                }
                continue;
            }
            int c = raw.indexOf(':');
            if (c < 0) {
                throw new SkillException("bad frontmatter line: '" + raw + "'");
            }
            key = raw.substring(0, c).strip();
            String value = raw.substring(c + 1).strip();
            int hash = value.indexOf(" #");
            if (hash >= 0 && !value.startsWith("\"") && !value.startsWith("'")) {
                value = value.substring(0, hash).strip();
            }
            if (value.startsWith("[") && value.endsWith("]")) {
                List<String> items = new ArrayList<>();
                for (String x : value.substring(1, value.length() - 1).split(",")) {
                    if (!x.isBlank()) {
                        items.add(scalar(x));
                    }
                }
                meta.put(key, items);
            } else if (List.of(">", "|", ">-", "|-", "").contains(value)) {
                meta.put(key, "");
            } else {
                meta.put(key, scalar(value));
            }
        }
        StringBuilder body = new StringBuilder();
        for (int i = end + 1; i < lines.length; i++) {
            body.append(lines[i]).append('\n');
        }
        return new Parsed(meta, body.toString().strip());
    }

    public static List<String> asList(Object v) {
        if (v instanceof List<?> l) {
            return l.stream().map(String::valueOf).filter(s -> !s.isBlank()).toList();
        }
        if (v instanceof String s && !s.isBlank()) {
            return List.of(s.split(",")).stream().map(String::strip).filter(x -> !x.isEmpty()).toList();
        }
        return List.of();
    }
}
