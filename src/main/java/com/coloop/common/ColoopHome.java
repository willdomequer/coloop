package com.coloop.common;

import java.nio.file.Files;
import java.nio.file.Path;

/** State directory: {@code $COLOOP_HOME} or {@code ~/.coloop-java} (kept apart from the Python edition's data). */
public final class ColoopHome {
    public static final String ENV = "COLOOP_HOME";
    public static final String VERSION = "0.1.0";

    private ColoopHome() {
    }

    public static Path path() {
        String override = System.getProperty("coloop.home", System.getenv(ENV));
        if (override != null && !override.isBlank()) {
            return Path.of(override.replaceFirst("^~", System.getProperty("user.home")));
        }
        return Path.of(System.getProperty("user.home"), ".coloop-java");
    }

    public static Path ensure() {
        Path home = path();
        try {
            Files.createDirectories(home);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("cannot create " + home, e);
        }
        return home;
    }
}
