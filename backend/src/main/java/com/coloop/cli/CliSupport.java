package com.coloop.cli;

import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.coloop.ColoopApplication;
import com.coloop.agent.event.RunEvent;
import com.coloop.audit.service.AuditService;
import com.coloop.common.Json;
import com.coloop.config.ColoopConfig;
import com.coloop.config.ConfigService;
import com.coloop.cron.service.CronService;
import com.coloop.security.PermissionPolicy;
import com.coloop.session.model.SessionEntity;
import com.coloop.session.service.SessionService;

/** 各命令共用的部分：加载配置、Spring 上下文（存储）、查找会话、格式化。 */
public final class CliSupport {
    private CliSupport() {
    }

    /** 以退出码结束命令，可附带一条红色提示。 */
    public static final class CliExit extends RuntimeException {
        private final int code;

        public CliExit(int code, String message) {
            super(message);
            this.code = code;
        }

        public int code() {
            return code;
        }
    }

    public static ColoopConfig loadConfig() {
        try {
            return ConfigService.load();
        } catch (IllegalArgumentException e) { // TOML / 结构不合法：给一行清楚的提示，而不是堆栈
            throw new CliExit(2, "config error: " + e.getMessage());
        }
    }

    public static String checkMode(String mode) {
        if (mode == null) {
            return null;
        }
        String m = mode.strip().toLowerCase().replace('-', '_');
        if (!PermissionPolicy.MODES.containsKey(m)) {
            throw new CliExit(2, "unknown permission mode '" + mode + "'; choose from: "
                    + String.join(", ", PermissionPolicy.MODES.keySet()));
        }
        return m;
    }

    /** 带存储（SQLite + MyBatis）的 Spring 上下文，不启动 Web 服务；终端里只保留警告级日志。 */
    public static Services open(String... extraArgs) {
        loadConfig(); // 尽早失败，给出可读的错误
        List<String> args = new ArrayList<>(List.of("--logging.level.com.coloop=WARN", "--spring.main.log-startup-info=false"));
        args.addAll(List.of(extraArgs));
        ConfigurableApplicationContext ctx = new SpringApplicationBuilder(ColoopApplication.class)
                .web(WebApplicationType.NONE).bannerMode(Banner.Mode.OFF).logStartupInfo(false)
                .run(args.toArray(String[]::new));
        return new Services(ctx);
    }

    /** 命令需要的 Bean；配置中关闭存储时 {@link #sessions()} 为 null。 */
    public record Services(ConfigurableApplicationContext ctx) implements AutoCloseable {
        public ColoopConfig config() {
            return ctx.getBean(ColoopConfig.class);
        }

        public SessionService sessions() {
            return config().getStorage().isEnabled() ? ctx.getBean(SessionService.class) : null;
        }

        public AuditService audit() {
            return ctx.getBean(AuditService.class);
        }

        public CronService cron() {
            return ctx.getBean(CronService.class);
        }

        @Override
        public void close() {
            ctx.close();
        }
    }

    /** --session ID（可用前缀）或 --continue（本工作区最近的会话）→ 已有会话 id。 */
    public static String resolveSession(SessionService store, String session, boolean cont, Path workspace) {
        if (store == null || (session == null && !cont)) {
            return null;
        }
        SessionEntity info = session != null ? store.find(session) : store.latest(workspace);
        if (info == null) {
            throw new CliExit(1, "no session found: " + (session != null ? session : "nothing to continue in " + workspace));
        }
        return info.getId();
    }

    /** 存储里的 UTC ISO 时间 → 本地 {@code yyyy-MM-dd HH:mm:ss}。 */
    public static String local(String iso) {
        if (iso == null || iso.isEmpty()) {
            return "";
        }
        try {
            return OffsetDateTime.parse(iso).atZoneSameInstant(ZoneId.systemDefault())
                    .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        } catch (RuntimeException e) {
            return iso;
        }
    }

    /** 把运行事件转成 JSON 对象：snake_case 字段加 {@code kind}（供 {@code coloop run --json} 使用）。 */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> eventMap(RunEvent ev) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kind", ev.kind());
        if (ev instanceof RunEvent.SubagentEvent s) {
            out.put("run_id", s.runId());
            out.put("meta", s.meta());
            out.put("event", eventMap(s.event()));
            return out;
        }
        Json.convert(ev, Map.class).forEach((k, v) -> out.put(snake(String.valueOf(k)), v));
        return out;
    }

    static String snake(String camel) {
        return camel.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase();
    }

    public static String oneLine(String s, int max) {
        String t = s == null ? "" : s.replace('\n', ' ');
        return t.length() <= max ? t : t.substring(0, max);
    }
}
