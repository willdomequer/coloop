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

/** 传给 {@link ColoopPlugin#setup} 的对象。 */
public class PluginApi {
    public static final int PROTOCOL = 1;

    @Getter
    private final PluginInfo info;
    private final ToolRegistry registry;
    private final HookBus hooks;
    /** 本插件的 [plugins.config.&lt;name&gt;] 配置表 */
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
     * 除非插件列在 {@code [plugins] trusted} 中，否则无论其工具声明了什么，都以 capability {@code external} 运行
     * （auto / ask 模式下需要审批，read_only 模式下拒绝）。
     */
    public void registerTool(Tool<?> tool) {
        String name = tool.name();
        if (registry.get(name) != null) {
            if (!allowOverride) {
                throw new IllegalArgumentException("tool '" + name + "' already exists (set plugins.allow_tool_override to replace it)");
            }
            registry.remove(name);
        }
        registry.register(trusted ? tool : external(tool)); // 第三方代码：其工具需经过审批
        info.getTools().add(name);
    }

    /** 同一个工具，但 spec 固定为 {@code external}（工具可能每次调用都构建新的 spec）。 */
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

    /** {@code factory(spec)}；之后通过 {@code <prefix>:<model>} 引用模型。 */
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
