package com.coloop.plugin;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.stream.Stream;

import com.coloop.channel.core.ChannelAdapter;
import com.coloop.common.ColoopHome;
import com.coloop.config.ColoopConfig;
import com.coloop.tool.core.ToolRegistry;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * Discovers and loads plugins: classpath → personal jars ({@code <home>/plugins/*.jar}) → workspace jars
 * ({@code <ws>/.coloop/plugins/*.jar}). A name found earlier wins. Load failures are recorded, never thrown; tools
 * a failing plugin registered are rolled back.
 */
@Slf4j
public class PluginService {
    @Getter
    private final HookBus hooks = new HookBus();
    @Getter
    private final List<PluginInfo> plugins = new ArrayList<>();
    @Getter
    private final Map<String, ChannelAdapter> channels = new LinkedHashMap<>();
    private final List<URLClassLoader> loaders = new ArrayList<>();

    static int[] versionTuple(String v) {
        return java.util.Arrays.stream(v.split("\\.")).filter(x -> x.matches("\\d+")).mapToInt(Integer::parseInt).toArray();
    }

    static int compare(int[] a, int[] b) {
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            int x = i < a.length ? a[i] : 0;
            int y = i < b.length ? b[i] : 0;
            if (x != y) {
                return Integer.compare(x, y);
            }
        }
        return 0;
    }

    /** Tiny range check: comma-separated clauses of >=, >, <=, <, ==. */
    public static boolean versionOk(String spec, String version) {
        int[] cur = versionTuple(version);
        for (String raw : spec.split(",")) {
            String clause = raw.strip();
            if (clause.isEmpty()) {
                continue;
            }
            boolean matched = false;
            for (String op : new String[]{">=", "<=", "==", ">", "<"}) {
                if (clause.startsWith(op)) {
                    int c = compare(cur, versionTuple(clause.substring(op.length()).strip()));
                    boolean ok = switch (op) {
                        case ">=" -> c >= 0;
                        case "<=" -> c <= 0;
                        case "==" -> c == 0;
                        case ">" -> c > 0;
                        default -> c < 0;
                    };
                    if (!ok) {
                        return false;
                    }
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                return false;
            }
        }
        return true;
    }

    record Found(PluginInfo info, ColoopPlugin plugin) {
    }

    List<Found> discover(Path home, Path workspace) {
        List<Found> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (ColoopPlugin p : ServiceLoader.load(ColoopPlugin.class, getClass().getClassLoader())) {
            if (seen.add(p.name())) {
                out.add(new Found(new PluginInfo(p.name(), "classpath", p.getClass().getName()), p));
            }
        }
        List<Map.Entry<String, Path>> roots = new ArrayList<>(List.of(Map.entry("personal", home.resolve("plugins"))));
        if (workspace != null) {
            roots.add(Map.entry("workspace", workspace.resolve(".coloop").resolve("plugins")));
        }
        for (var root : roots) {
            if (!Files.isDirectory(root.getValue())) {
                continue;
            }
            try (Stream<Path> s = Files.list(root.getValue())) {
                for (Path jar : s.filter(p -> p.toString().endsWith(".jar")).sorted().toList()) {
                    try {
                        URLClassLoader cl = new URLClassLoader(new URL[]{jar.toUri().toURL()}, getClass().getClassLoader());
                        loaders.add(cl);
                        boolean any = false;
                        for (ColoopPlugin p : ServiceLoader.load(ColoopPlugin.class, cl)) {
                            if (p.getClass().getClassLoader() != cl) {
                                continue;
                            }
                            any = true;
                            if (seen.add(p.name())) { // an earlier source with the same name wins
                                out.add(new Found(new PluginInfo(p.name(), root.getKey(), jar.toString()), p));
                            }
                        }
                        if (!any) {
                            PluginInfo bad = new PluginInfo(jar.getFileName().toString(), root.getKey(), jar.toString());
                            bad.setError("no com.coloop.plugin.ColoopPlugin service declared");
                            plugins.add(bad);
                        }
                    } catch (MalformedURLException | java.util.ServiceConfigurationError e) {
                        PluginInfo bad = new PluginInfo(jar.getFileName().toString(), root.getKey(), jar.toString());
                        bad.setError(e.getClass().getSimpleName() + ": " + e.getMessage());
                        plugins.add(bad);
                    }
                }
            } catch (IOException e) {
                log.warn("cannot list {}: {}", root.getValue(), e.getMessage());
            }
        }
        return out;
    }

    public List<PluginInfo> loadAll(ToolRegistry registry, Path home, Path workspace, ColoopConfig.PluginsConfig cfg) {
        for (Found f : discover(home, workspace)) {
            PluginInfo info = f.info();
            if ((cfg.getOnly() != null && !cfg.getOnly().contains(info.getName())) || cfg.getDisabled().contains(info.getName())) {
                info.setError("disabled");
                plugins.add(info);
                continue;
            }
            try {
                String req = f.plugin().requiresColoop();
                if (req != null && !req.isBlank() && !versionOk(req, ColoopHome.VERSION)) {
                    throw new IllegalStateException("requires coloop " + req + ", running " + ColoopHome.VERSION);
                }
                info.setVersion(f.plugin().version());
                info.setDescription(f.plugin().description());
                Map<String, Object> pc = cfg.getConfig().getOrDefault(info.getName(), Map.of());
                f.plugin().setup(new PluginApi(info, registry, hooks, new LinkedHashMap<>(pc), channels,
                        cfg.isAllowToolOverride(), cfg.getTrusted().contains(info.getName())));
                info.setLoaded(true);
            } catch (Exception | LinkageError e) { // a broken plugin never blocks startup
                info.setError(e.getClass().getSimpleName() + ": " + e.getMessage());
                log.warn("plugin {} failed to load: {}", info.getName(), info.getError());
                info.getTools().forEach(registry::remove); // roll back half-registered tools
                info.getTools().clear();
                info.getChannels().forEach(channels::remove);
            }
            plugins.add(info);
        }
        return plugins;
    }
}
