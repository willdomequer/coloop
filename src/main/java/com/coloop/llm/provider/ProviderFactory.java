package com.coloop.llm.provider;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.Function;

import com.coloop.llm.model.ModelInfo;

/** {@code provider:model} spec → configured Provider; built-in model catalogue; plugin-registered providers. */
public final class ProviderFactory {
    /** name → {base_url, api_key_env}; 混元: key in HY_API_KEY, URL in HK_API_BASE (may be a full /chat/completions URL). */
    static final Map<String, String[]> DEFAULTS = new LinkedHashMap<>();
    static final Map<String, String> BASE_URL_ENV = Map.of("hunyuan", "HK_API_BASE");
    static final Map<String, List<ModelInfo>> KNOWN_MODELS = Map.of(
            "anthropic", List.of(new ModelInfo("claude-sonnet-4-5", "Claude Sonnet 4.5", 200_000),
                    new ModelInfo("claude-opus-4-1", "Claude Opus 4.1", 200_000),
                    new ModelInfo("claude-haiku-4-5", "Claude Haiku 4.5", 200_000)),
            "hunyuan", List.of(new ModelInfo("hy4", "混元 Hy4，MoE 770B/激活 49B，面向 Agent、Coding 与生产力场景", 1_048_576),
                    new ModelInfo("hy4-flash", "混元 Hy4-flash，轻量快速版", 1_048_576)));
    /** prefix → factory(spec), contributed by plugins. */
    public static final Map<String, Function<String, Provider>> PLUGIN_PROVIDERS = new java.util.concurrent.ConcurrentHashMap<>();

    static {
        DEFAULTS.put("openai", new String[]{"https://api.openai.com/v1", "OPENAI_API_KEY"});
        DEFAULTS.put("openrouter", new String[]{"https://openrouter.ai/api/v1", "OPENROUTER_API_KEY"});
        DEFAULTS.put("deepseek", new String[]{"https://api.deepseek.com/v1", "DEEPSEEK_API_KEY"});
        DEFAULTS.put("anthropic", new String[]{"https://api.anthropic.com", "ANTHROPIC_API_KEY"});
        DEFAULTS.put("ollama", new String[]{"http://localhost:11434/v1", null});
        DEFAULTS.put("vllm", new String[]{"http://localhost:8000/v1", null});
        DEFAULTS.put("lmstudio", new String[]{"http://localhost:1234/v1", null});
        DEFAULTS.put("hunyuan", new String[]{null, "HY_API_KEY"});
    }

    private ProviderFactory() {
    }

    public static Provider create(String spec) {
        return create(spec, System::getenv);
    }

    public static Provider create(String spec, Function<String, String> env) {
        String name = ModelSpec.parse(spec).provider();
        Function<String, Provider> plugin = PLUGIN_PROVIDERS.get(name);
        if (plugin != null) {
            return plugin.apply(spec);
        }
        String[] cfg = DEFAULTS.get(name);
        if (cfg == null) {
            TreeSet<String> known = new TreeSet<>(DEFAULTS.keySet());
            known.addAll(PLUGIN_PROVIDERS.keySet());
            throw new ProviderConfigException("unknown provider '" + name + "' (known: " + String.join(", ", known) + ")");
        }
        String urlEnv = BASE_URL_ENV.getOrDefault(name, name.toUpperCase() + "_BASE_URL");
        String baseUrl = blankToNull(env.apply(urlEnv));
        if (baseUrl == null) {
            baseUrl = cfg[0];
        }
        String keyEnv = cfg[1];
        String apiKey = keyEnv != null ? blankToNull(env.apply(keyEnv)) : null;
        if (keyEnv != null && apiKey == null) {
            throw new ProviderConfigException("missing API key: set " + keyEnv);
        }
        if (baseUrl == null) {
            throw new ProviderConfigException("missing base URL: set " + urlEnv);
        }
        return switch (name) {
            case "anthropic" -> new AnthropicProvider(apiKey, baseUrl);
            case "ollama" -> new OllamaProvider(baseUrl);
            default -> new OpenAiCompatProvider(apiKey, baseUrl);
        };
    }

    public static List<ModelInfo> knownModels(String spec) {
        return KNOWN_MODELS.getOrDefault(ModelSpec.parse(spec).provider(), List.of());
    }

    /** Models offered by the provider of {@code spec}, via its /models endpoint. */
    public static List<ModelInfo> listModels(String spec, int timeoutSeconds) {
        return create(spec).listModels(timeoutSeconds).stream()
                .filter(m -> m.get("id") != null)
                .map(m -> new ModelInfo(String.valueOf(m.get("id")),
                        String.valueOf(m.getOrDefault("description", m.getOrDefault("display_name", ""))),
                        m.get("context_length") instanceof Number n ? n.intValue() : null))
                .toList();
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
