package com.coloop.app;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.coloop.agent.service.AgentLoop;
import com.coloop.channel.core.ChannelAdapter;
import com.coloop.channel.core.ChannelRouter;
import com.coloop.channel.telegram.TelegramChannel;
import com.coloop.channel.webhook.WebhookChannel;
import com.coloop.channel.wecom.WecomChannel;
import com.coloop.config.ColoopConfig;
import com.coloop.cron.model.CronJob;
import com.coloop.cron.service.CronScheduler;
import com.coloop.cron.service.CronService;
import com.coloop.gateway.rpc.ChatRpc;
import com.coloop.gateway.rpc.CronRpc;
import com.coloop.gateway.rpc.ExtensionRpc;
import com.coloop.gateway.rpc.KnowledgeRpc;
import com.coloop.gateway.rpc.RpcDispatcher;
import com.coloop.gateway.service.GatewayService;
import com.coloop.plugin.PluginService;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/** 常驻的 gateway：会话运行时 + RPC 路由 + 调度器 + 渠道，带 start/stop 生命周期。 */
@Slf4j
@Getter
public class GatewayRuntime {
    private final GatewayService gateway;
    private final RpcDispatcher dispatcher;
    private final PluginService plugins;
    private final CronService cron;
    private volatile CronScheduler scheduler;
    private volatile ChannelRouter channels;
    private final ColoopConfig config;

    public GatewayRuntime(AgentRuntime runtime, Path workspace, CronService cron, Map<String, ChannelAdapter> adapters) {
        AgentLoop loop = runtime.getLoop();
        this.config = loop.getConfig();
        this.plugins = runtime.getPlugins();
        this.cron = cron;
        this.gateway = new GatewayService(loop, workspace, config.getGateway().getMaxConcurrentRuns(),
                config.getGateway().getCollectWindowS());
        Map<String, ChannelAdapter> all = new LinkedHashMap<>(adapters == null ? Map.of() : adapters);
        all.putAll(plugins.getChannels());
        if (!all.isEmpty()) {
            double interval = all.containsKey("telegram") ? config.getChannels().getTelegram().getEditIntervalS() : 1.2;
            this.channels = new ChannelRouter(gateway, all, interval, plugins.getHooks());
        }
        this.dispatcher = new RpcDispatcher(List.of(new ChatRpc(gateway), new KnowledgeRpc(loop),
                new CronRpc(cron, () -> scheduler), new ExtensionRpc(plugins, () -> channels)));
    }

    /** 在 [channels.*] 下配置的适配器；缺少密钥时禁用该渠道并给出警告。 */
    public static Map<String, ChannelAdapter> configuredChannels(ColoopConfig cfg, java.util.function.Consumer<String> warn) {
        Map<String, ChannelAdapter> out = new LinkedHashMap<>();
        var ch = cfg.getChannels();
        if (ch.getWebhook().isEnabled()) {
            String secret = System.getenv(ch.getWebhook().getSecretEnv());
            if (secret == null || secret.isBlank()) {
                warn.accept("webhook channel disabled: set " + ch.getWebhook().getSecretEnv());
            } else {
                out.put("webhook", new WebhookChannel(secret, ch.getWebhook().getOutboundUrl(), ch.getWebhook().getTargets()));
            }
        }
        if (ch.getTelegram().isEnabled()) {
            String token = System.getenv(ch.getTelegram().getTokenEnv());
            if (token == null || token.isBlank()) {
                warn.accept("telegram channel disabled: set " + ch.getTelegram().getTokenEnv());
            } else {
                out.put("telegram", new TelegramChannel(token, ch.getTelegram().getAllowFrom(), ch.getTelegram().getApiBase()));
            }
        }
        var w = ch.getWecom();
        if (w.isEnabled()) {
            String bot = System.getenv(w.getBotIdEnv());
            String secret = System.getenv(w.getSecretEnv());
            if (bot == null || bot.isBlank() || secret == null || secret.isBlank()) {
                warn.accept("wecom channel disabled: set " + w.getBotIdEnv() + " and " + w.getSecretEnv());
            } else {
                out.put("wecom", new WecomChannel(bot, secret, w.getAllowFrom(), w.getUrl(), w.getEditIntervalS(),
                        w.getWelcome(), w.getThinkingText(), w.isShowThinking(), w.getThinkingTailBytes(), 30, 5));
            }
        } else if (present(w.getBotIdEnv()) && present(w.getSecretEnv())) {
            // 环境变量已配但开关没开：很常见的"没反应"原因，启动时明确提示
            warn.accept("wecom channel is off (channels.wecom.enabled = false) although " + w.getBotIdEnv() + " / "
                    + w.getSecretEnv() + " are set; set channels.wecom.enabled = true in coloop.toml");
        }
        return out;
    }

    private static boolean present(String env) {
        String v = System.getenv(env);
        return v != null && !v.isBlank();
    }

    public void start() {
        if (cron != null && config.getCron().isEnabled() && scheduler == null) {
            scheduler = new CronScheduler(gateway.getLoop(), cron, this::deliver,
                    (phase, payload) -> {
                        Map<String, Object> p = new LinkedHashMap<>(payload);
                        p.put("phase", phase);
                        gateway.broadcastAll("cron", p);
                    }, config.getCron().getTickS(), config.getCron().getRunTimeoutS(), gateway.getWorkspace(), null);
            scheduler.start();
        }
        if (channels != null) {
            channels.start();
        }
        plugins.getHooks().call("gateway_start", Map.of("workspace", gateway.getWorkspace().toString()));
    }

    String deliver(CronJob job, String text) {
        Map<String, Object> d = job.getDelivery() == null ? Map.of() : job.getDelivery();
        if (channels == null) {
            throw new IllegalStateException("no channels are enabled for delivery");
        }
        try {
            return channels.deliver(String.valueOf(d.get("channel")), String.valueOf(d.getOrDefault("peer_id", "default")), text);
        } catch (Exception e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    public void stop(double graceS) {
        gateway.shutdown(graceS, g -> {
            if (scheduler != null) {
                scheduler.stop(Math.min(g, 5));
            }
            if (channels != null) {
                channels.stop();
            }
            plugins.getHooks().call("gateway_stop", Map.of());
        });
    }
}
