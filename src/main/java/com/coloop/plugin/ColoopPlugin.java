package com.coloop.plugin;

/**
 * Plugin SPI. Implementations are discovered with {@link java.util.ServiceLoader} — from the application classpath
 * and from jars in {@code <home>/plugins} and {@code <workspace>/.coloop/plugins} (each jar declares its
 * implementation in {@code META-INF/services/com.coloop.plugin.ColoopPlugin}).
 */
public interface ColoopPlugin {
    String name();

    default String version() {
        return "";
    }

    default String description() {
        return "";
    }

    /** e.g. {@code ">=0.1,<0.2"}; empty = any */
    default String requiresColoop() {
        return "";
    }

    void setup(PluginApi api) throws Exception;
}
