package com.coloop.plugin;

import java.util.Map;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.coloop.channel.core.ChannelAdapter;
import com.coloop.llm.provider.Provider;
import com.coloop.llm.provider.ProviderFactory;
import com.coloop.tool.core.Capability;
import com.coloop.tool.core.Tool;
import com.coloop.tool.core.ToolSpec;
import com.coloop.tool.core.ToolRegistry;

import lombok.Getter;

/** The object handed to {@link ColoopPlugin#setup}. */
public class PluginApi {
    public static final int PROTOCOL = 1;

    @Getter
    private final PluginInfo info;
    private final ToolRegistry registry;
    private final HookBus hooks;
    /** this plugin's [plugins.config.&lt;name&gt;] table */
    @Getter
    private final Map<String, Object> config;
    private final Map<String, ChannelAdapter> channels;
    private final boolean allowOverride;
    @Getter
    private final boolean trusted;
    @Getter
    private final Logger log;

    PluginApi(PluginInfo info, ToolRegistry registry, HookBus hooks, Map<String, Object> config,
              Map<String, ChannelAdapter> channels, boolean allowOverride, boolean trusted) {
        this.info = info;
        this.registry = registry;
        this.hooks = hooks;
        this.config = config;
        this.channels = channels;
        this.allowOverride = allowOverride;
        this.trusted = trusted;
        this.log = LoggerFactory.getLogger("coloop.plugin." + info.getName());
    }

    /**
     * Unless the plugin is listed in {@code [plugins] trusted}, its tools run with capability {@code external}
     * (approval needed in auto / ask modes, refused in read_only) whatever they declare.
     */
    public void registerTool(Tool<?> tool) {
        String name = tool.name();
        if (registry.get(name) != null) {
            if (!allowOverride) {
                throw new IllegalArgumentException("tool '" + name + "' already exists (set plugins.allow_tool_override to replace it)");
            }
            registry.remove(name);
        }
        registry.register(trusted ? tool : external(tool)); // third-party code: its tools go through approval
        info.getTools().add(name);
    }

    /** The same tool with a fixed {@code external} spec (a tool may build a fresh spec on every call). */
    static <A> Tool<A> external(Tool<A> tool) {
        ToolSpec spec = tool.spec().toBuilder().capability(Capability.EXTERNAL).build();
        return new Tool<>() {
            @Override
            public ToolSpec spec() {
                return spec;
            }

            @Override
            public String call(com.coloop.tool.core.ToolContext ctx, A args) throws Exception {
                return tool.call(ctx, args);
            }
        };
    }

    /** {@code factory(spec)}; models are then addressed as {@code <prefix>:<model>}. */
    public void registerProvider(String prefix, Function<String, Provider> factory) {
        ProviderFactory.PLUGIN_PROVIDERS.put(prefix, factory);
        info.getProviders().add(prefix);
    }

    public void registerChannel(String name, ChannelAdapter adapter) {
        channels.put(name, adapter);
        info.getChannels().add(name);
    }

    public void on(String hook, HookBus.Handler fn) {
        hooks.on(hook, fn, info.getName());
        info.getHooks().add(hook);
    }
}
