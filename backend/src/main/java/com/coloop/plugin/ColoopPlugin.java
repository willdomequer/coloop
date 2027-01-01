package com.coloop.plugin;

/**
 * 插件 SPI。实现类通过 {@link java.util.ServiceLoader} 发现 —— 来源包括应用 classpath，
 * 以及 {@code <home>/plugins} 和 {@code <workspace>/.coloop/plugins} 中的 jar（每个 jar 在
 * {@code META-INF/services/com.coloop.plugin.ColoopPlugin} 中声明其实现类）。
 */
public interface ColoopPlugin {
    String name();

    default String version() {
        return "";
    }

    default String description() {
        return "";
    }

    /** 例如 {@code ">=0.1,<0.2"}；为空表示任意版本 */
    default String requiresColoop() {
        return "";
    }

    void setup(PluginApi api) throws Exception;
}
