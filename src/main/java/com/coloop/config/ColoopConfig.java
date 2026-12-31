package com.coloop.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import lombok.Data;

/** {@code coloop.toml}: same sections and keys as the Python edition (snake_case in the file). */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ColoopConfig {
    private ModelConfig model = new ModelConfig();
    private PermissionsConfig permissions = new PermissionsConfig();
    private AgentConfig agent = new AgentConfig();
    private ContextConfig context = new ContextConfig();
    private StorageConfig storage = new StorageConfig();
    private MemoryConfig memory = new MemoryConfig();
    private SkillsConfig skills = new SkillsConfig();
    private GatewayConfig gateway = new GatewayConfig();
    private PluginsConfig plugins = new PluginsConfig();
    private CronConfig cron = new CronConfig();
    private SubagentsConfig subagents = new SubagentsConfig();
    private ChannelsConfig channels = new ChannelsConfig();

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class ModelConfig {
        private String primary = "hunyuan:hy4";
        private List<String> fallback = new ArrayList<>();
        private String utility;
        private Double temperature;
        @JsonProperty("max_tokens")
        private Integer maxTokens;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class PermissionsConfig {
        /** read_only | ask | auto | full */
        private String mode = "auto";
        @JsonProperty("approval_timeout_s")
        private double approvalTimeoutS = 300.0;
        /** command prefixes that never need approval */
        private List<String> allow = new ArrayList<>();
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class AgentConfig {
        @JsonProperty("max_turns")
        private int maxTurns = 40;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class ContextConfig {
        /** override the model's context window (tokens) */
        private Integer window;
        @JsonProperty("compact_threshold")
        private double compactThreshold = 0.75;
        @JsonProperty("protect_last_n")
        private int protectLastN = 20;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class StorageConfig {
        private boolean enabled = true;
        @JsonProperty("fts_tokenizer")
        private String ftsTokenizer = "trigram";
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class MemoryConfig {
        private boolean enabled = true;
        @JsonProperty("memory_chars")
        private int memoryChars = 8000;
        @JsonProperty("user_chars")
        private int userChars = 4000;
        @JsonProperty("recall_max")
        private int recallMax = 3;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class SkillsConfig {
        private boolean enabled = true;
        /** allow skill_manage to create/patch skills in skills/learned */
        private boolean workshop = false;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class GatewayConfig {
        /** non-loopback binds always require a token */
        private String bind = "127.0.0.1";
        private int port = 18790;
        private String token = "";
        @JsonProperty("max_concurrent_runs")
        private int maxConcurrentRuns = 4;
        @JsonProperty("collect_window_s")
        private double collectWindowS = 4.0;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class PluginsConfig {
        private boolean enabled = true;
        /** load just these plugins (null = all discovered) */
        private List<String> only;
        private List<String> disabled = new ArrayList<>();
        /** keep declared tool capability (else: external → approval) */
        private List<String> trusted = new ArrayList<>();
        @JsonProperty("allow_tool_override")
        private boolean allowToolOverride = false;
        /** per-plugin settings: [plugins.config.&lt;name&gt;] */
        private Map<String, Map<String, Object>> config = new LinkedHashMap<>();
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class CronConfig {
        private boolean enabled = true;
        @JsonProperty("tick_s")
        private double tickS = 15.0;
        @JsonProperty("run_timeout_s")
        private double runTimeoutS = 900.0;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class SubagentsConfig {
        private boolean enabled = true;
        @JsonProperty("max_depth")
        private int maxDepth = 2;
        @JsonProperty("max_parallel")
        private int maxParallel = 4;
        @JsonProperty("max_global")
        private int maxGlobal = 8;
        @JsonProperty("max_turns")
        private int maxTurns = 15;
        @JsonProperty("timeout_s")
        private double timeoutS = 600.0;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ChannelsConfig {
        private TelegramConfig telegram = new TelegramConfig();
        private WebhookConfig webhook = new WebhookConfig();
        private WecomConfig wecom = new WecomConfig();
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class TelegramConfig {
        private boolean enabled = false;
        @JsonProperty("token_env")
        private String tokenEnv = "TELEGRAM_BOT_TOKEN";
        /** chat ids; empty → pairing code required */
        @JsonProperty("allow_from")
        private List<String> allowFrom = new ArrayList<>();
        @JsonProperty("api_base")
        private String apiBase = "https://api.telegram.org";
        @JsonProperty("edit_interval_s")
        private double editIntervalS = 1.2;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class WebhookConfig {
        private boolean enabled = false;
        /** HMAC-SHA256 key for inbound and outbound signatures */
        @JsonProperty("secret_env")
        private String secretEnv = "COLOOP_WEBHOOK_SECRET";
        /** where replies / cron results are POSTed */
        @JsonProperty("outbound_url")
        private String outboundUrl = "";
        /** peer_id -> URL (overrides outbound_url) */
        private Map<String, String> targets = new LinkedHashMap<>();
    }

    /** 企业微信智能机器人（长连接）. Built in here; the Python edition ships it as a plugin. */
    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class WecomConfig {
        private boolean enabled = false;
        @JsonProperty("bot_id_env")
        private String botIdEnv = "WECOM_BOT_ID";
        @JsonProperty("secret_env")
        private String secretEnv = "WECOM_BOT_SECRET";
        private String url = "wss://openws.work.weixin.qq.com";
        /** userids; ["*"] = everyone; empty → pairing code */
        @JsonProperty("allow_from")
        private List<String> allowFrom = new ArrayList<>();
        private String welcome = "";
        @JsonProperty("edit_interval_s")
        private double editIntervalS = 2.5;
        @JsonProperty("thinking_text")
        private String thinkingText = "思考中…";
        @JsonProperty("show_thinking")
        private boolean showThinking = true;
        @JsonProperty("thinking_tail_bytes")
        private int thinkingTailBytes = 600;
    }
}
