package com.coloop.cron.service;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.coloop.cron.model.ScheduleException;

/** 5-field cron, {@code every 30m}, {@code @once <ISO time>}, and @hourly/@daily/@weekly/… aliases. */
public record Schedule(String kind, String expr, List<Set<Integer>> fields, boolean domStar, boolean dowStar,
                       Duration interval, LocalDateTime at, ZoneId atZone) {
    public static final Duration MIN_INTERVAL = Duration.ofMinutes(1);
    private static final Map<String, String> ALIASES = Map.of("@hourly", "0 * * * *", "@daily", "0 0 * * *",
            "@midnight", "0 0 * * *", "@weekly", "0 0 * * 0", "@monthly", "0 0 1 * *", "@yearly", "0 0 1 1 *",
            "@annually", "0 0 1 1 *");
    private static final Pattern EVERY = Pattern.compile("^every\\s+(\\d+)\\s*(s|sec|m|min|h|hr|hour|d|day)s?$",
            Pattern.CASE_INSENSITIVE);
    private static final Map<String, Integer> UNITS = Map.of("s", 1, "sec", 1, "m", 60, "min", 60, "h", 3600,
            "hr", 3600, "hour", 3600, "d", 86400, "day", 86400);
    private static final int[][] BOUNDS = {{0, 59}, {0, 23}, {1, 31}, {1, 12}, {0, 7}};
    private static final Map<String, Integer> NAMES = Map.ofEntries(Map.entry("jan", 1), Map.entry("feb", 2),
            Map.entry("mar", 3), Map.entry("apr", 4), Map.entry("may", 5), Map.entry("jun", 6), Map.entry("jul", 7),
            Map.entry("aug", 8), Map.entry("sep", 9), Map.entry("oct", 10), Map.entry("nov", 11), Map.entry("dec", 12),
            Map.entry("sun", 0), Map.entry("mon", 1), Map.entry("tue", 2), Map.entry("wed", 3), Map.entry("thu", 4),
            Map.entry("fri", 5), Map.entry("sat", 6));

    public static ZoneId zone(String tz) {
        if (tz == null || tz.isBlank()) {
            return null;
        }
        try {
            return ZoneId.of(tz);
        } catch (DateTimeException e) {
            throw new ScheduleException("unknown timezone '" + tz + "'");
        }
    }

    public static Schedule parse(String expr) {
        return parse(expr, MIN_INTERVAL);
    }

    public static Schedule parse(String expr, Duration minInterval) {
        String text = String.join(" ", expr.trim().split("\\s+"));
        if (text.isEmpty()) {
            throw new ScheduleException("empty schedule");
        }
        Matcher m = EVERY.matcher(text);
        if (m.matches()) {
            Duration d = Duration.ofSeconds(Long.parseLong(m.group(1)) * UNITS.get(m.group(2).toLowerCase()));
            if (d.compareTo(minInterval) < 0) {
                throw new ScheduleException("interval must be at least " + human(minInterval));
            }
            return new Schedule("every", text, List.of(), true, true, d, null, null);
        }
        if (text.toLowerCase().startsWith("@once")) {
            String raw = text.substring(5).strip();
            try {
                if (raw.matches(".*([+-]\\d{2}:?\\d{2}|Z)$")) {
                    ZonedDateTime z = java.time.OffsetDateTime.parse(raw).toZonedDateTime();
                    return new Schedule("once", text, List.of(), true, true, null, z.toLocalDateTime(), z.getZone());
                }
                return new Schedule("once", text, List.of(), true, true, null, LocalDateTime.parse(raw), null);
            } catch (DateTimeException e) {
                throw new ScheduleException("@once needs an ISO time, e.g. @once 2026-12-31T09:00");
            }
        }
        text = ALIASES.getOrDefault(text.toLowerCase(), text);
        String[] parts = text.split(" ");
        if (parts.length != 5) {
            throw new ScheduleException("cron needs 5 fields: minute hour day month weekday (or 'every 30m' / '@once …')");
        }
        List<Set<Integer>> fields = new java.util.ArrayList<>();
        for (int i = 0; i < 5; i++) {
            Set<Integer> values = field(parts[i], BOUNDS[i][0], BOUNDS[i][1]);
            if (i == 4 && values.remove(7)) { // 7 == Sunday
                values.add(0);
            }
            fields.add(Set.copyOf(values));
        }
        return new Schedule("cron", text, List.copyOf(fields), parts[2].equals("*"), parts[4].equals("*"), null, null, null);
    }

    private static Set<Integer> field(String text, int lo, int hi) {
        Set<Integer> out = new TreeSet<>();
        for (String raw : text.toLowerCase().split(",")) {
            String part = raw;
            int step = 1;
            int slash = part.indexOf('/');
            if (slash >= 0) {
                String s = part.substring(slash + 1);
                if (!s.matches("\\d+") || Integer.parseInt(s) == 0) {
                    throw new ScheduleException("bad step '" + s + "'");
                }
                step = Integer.parseInt(s);
                part = part.substring(0, slash);
            }
            int a;
            int b;
            if (part.equals("*") || part.isEmpty()) {
                a = lo;
                b = hi;
            } else if (part.contains("-")) {
                String[] xy = part.split("-", 2);
                a = num(xy[0]);
                b = num(xy[1]);
            } else {
                a = num(part);
                b = step > 1 ? hi : a;
            }
            if (!(lo <= a && a <= hi && lo <= b && b <= hi && a <= b)) {
                throw new ScheduleException("value out of range in '" + text + "' (" + lo + "-" + hi + ")");
            }
            for (int v = a; v <= b; v += step) {
                out.add(v);
            }
        }
        return out;
    }

    private static int num(String s) {
        if (NAMES.containsKey(s)) {
            return NAMES.get(s);
        }
        if (!s.matches("\\d+")) {
            throw new ScheduleException("bad cron value '" + s + "'");
        }
        return Integer.parseInt(s);
    }

    /** First fire time strictly after {@code after}; null when a one-shot is in the past. */
    public ZonedDateTime nextAfter(ZonedDateTime after, String tz) {
        ZoneId z = zone(tz) != null ? zone(tz) : after.getZone();
        switch (kind) {
            case "once" -> {
                ZonedDateTime t = at.atZone(atZone != null ? atZone : z);
                return t.isAfter(after) ? t : null;
            }
            case "every" -> {
                return after.plus(interval);
            }
            default -> {
                ZonedDateTime local = after.withZoneSameInstant(z).truncatedTo(ChronoUnit.MINUTES).plusMinutes(1);
                Set<Integer> minute = fields.get(0);
                Set<Integer> hour = fields.get(1);
                Set<Integer> dom = fields.get(2);
                Set<Integer> month = fields.get(3);
                Set<Integer> dow = fields.get(4);
                for (int i = 0; i < 366 * 24 * 60; i++) { // bounded scan; the jumps make it fast
                    if (!month.contains(local.getMonthValue())) {
                        local = local.withDayOfMonth(1).withHour(0).withMinute(0).plusMonths(1);
                        continue;
                    }
                    boolean domOk = dom.contains(local.getDayOfMonth());
                    boolean dowOk = dow.contains(local.getDayOfWeek().getValue() % 7);
                    boolean dayOk = (domStar || dowStar) ? (domOk && dowOk) : (domOk || dowOk);
                    if (!dayOk) {
                        local = local.withHour(0).withMinute(0).plusDays(1);
                        continue;
                    }
                    if (!hour.contains(local.getHour())) {
                        local = local.withMinute(0).plusHours(1);
                        continue;
                    }
                    if (!minute.contains(local.getMinute())) {
                        local = local.plusMinutes(1);
                        continue;
                    }
                    return local;
                }
                return null;
            }
        }
    }

    public String describe() {
        return switch (kind) {
            case "every" -> "每 " + human(interval);
            case "once" -> "一次性 " + (at == null ? "" : at.toString());
            default -> "cron " + expr;
        };
    }

    static String human(Duration d) {
        long s = d.getSeconds();
        if (s >= 86400 && s % 86400 == 0) {
            return s / 86400 + " 天";
        }
        if (s >= 3600 && s % 3600 == 0) {
            return s / 3600 + " 小时";
        }
        if (s >= 60 && s % 60 == 0) {
            return s / 60 + " 分钟";
        }
        return s + " 秒";
    }
}
