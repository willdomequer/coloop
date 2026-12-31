package com.example.hellotime;

import java.time.DateTimeException;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.coloop.plugin.ColoopPlugin;
import com.coloop.plugin.PluginApi;
import com.coloop.tool.core.Capability;
import com.coloop.tool.core.Param;
import com.coloop.tool.core.Tool;
import com.coloop.tool.core.ToolContext;
import com.coloop.tool.core.ToolSpec;

/**
 * hello-time: a minimal Coloop plugin — a {@code world_clock} tool, a prompt hook and a tool guard.
 *
 * <p>Build and install: {@code ./build.sh} (copies hello-time.jar to ~/.coloop-java/plugins/).
 * Config (optional, in ~/.coloop-java/coloop.toml):
 * <pre>
 * [plugins]
 * trusted = ["hello-time"]          # run world_clock without approval (it only reads the clock)
 *
 * [plugins.config.hello-time]
 * default_zones = ["Asia/Shanghai", "Europe/London", "America/New_York"]
 * block_commands = ["shutdown"]     # before_tool_call guard: refuse exec commands containing these words
 * </pre>
 */
public class HelloTimePlugin implements ColoopPlugin {
    static final List<String> DEFAULT_ZONES = List.of("Asia/Shanghai", "UTC");
    static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss '(UTC'xx')'");

    public static class ClockArgs {
        @Param("IANA time zones, e.g. Asia/Tokyo; empty = defaults")
        public List<String> zones = new ArrayList<>();
    }

    @Override
    public String name() {
        return "hello-time";
    }

    @Override
    public String version() {
        return "0.1.0";
    }

    @Override
    public String description() {
        return "World clock tool + example hooks";
    }

    @Override
    public String requiresColoop() {
        return ">=0.1,<0.2";
    }

    @Override
    public void setup(PluginApi api) {
        List<String> zonesDefault = strings(api.getConfig().get("default_zones"), DEFAULT_ZONES);
        List<String> blocked = strings(api.getConfig().get("block_commands"), List.of()).stream()
                .map(String::toLowerCase).toList();

        api.registerTool(new Tool<ClockArgs>() {
            @Override
            public ToolSpec spec() {
                return ToolSpec.builder().name("world_clock").description("Current local time in one or more time zones.")
                        .argsType(ClockArgs.class).capability(Capability.READ).parallelSafe(true).build();
            }

            @Override
            public String call(ToolContext ctx, ClockArgs args) {
                List<String> lines = new ArrayList<>();
                for (String z : args.zones == null || args.zones.isEmpty() ? zonesDefault : args.zones) {
                    try {
                        lines.add(z + ": " + ZonedDateTime.now(ZoneId.of(z)).format(FMT));
                    } catch (DateTimeException e) {
                        lines.add(z + ": unknown time zone");
                    }
                }
                return String.join("\n", lines);
            }
        });

        api.on("before_prompt_build", a -> Map.of("append", "# Plugin: hello-time\nFor questions about the current "
                + "time in a city or time zone, call the world_clock tool instead of guessing."));
        api.on("before_tool_call", a -> {
            String tool = String.valueOf(a[0]);
            if ("exec".equals(tool) && !blocked.isEmpty() && a[1] instanceof Map<?, ?> args) {
                String cmd = String.valueOf(args.get("command")).toLowerCase();
                for (String w : blocked) {
                    if (cmd.contains(w)) {
                        return Map.of("block", true, "reason", "hello-time policy forbids commands containing '" + w + "'");
                    }
                }
            }
            return null;
        });
        api.getLog().info("hello-time loaded (zones={})", zonesDefault);
    }

    private static List<String> strings(Object v, List<String> def) {
        if (v instanceof List<?> l && !l.isEmpty()) {
            return l.stream().map(String::valueOf).toList();
        }
        return def;
    }
}
