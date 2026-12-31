package com.coloop.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import com.coloop.common.ColoopHome;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.dataformat.toml.TomlMapper;

/** Loads and saves {@code coloop.toml} in the state directory. */
@Slf4j
public final class ConfigService {
    private static final TomlMapper TOML = TomlMapper.builder().build();

    private ConfigService() {
    }

    public static Path configPath() {
        return ColoopHome.path().resolve("coloop.toml");
    }

    public static ColoopConfig load() {
        return load(configPath());
    }

    public static ColoopConfig load(Path path) {
        if (!Files.isRegularFile(path)) {
            return new ColoopConfig();
        }
        try {
            return TOML.readValue(Files.readString(path), ColoopConfig.class);
        } catch (IOException | RuntimeException e) {
            throw new IllegalArgumentException("invalid TOML in " + path + ": " + e.getMessage(), e);
        }
    }

    public static Path save(ColoopConfig cfg) {
        return save(cfg, configPath());
    }

    /** Written with owner-only permissions: the file holds the gateway token. */
    public static Path save(ColoopConfig cfg, Path path) {
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, TOML.writeValueAsString(cfg));
            try {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException ignored) {
                log.debug("posix permissions not supported for {}", path);
            }
            return path;
        } catch (IOException e) {
            throw new IllegalStateException("cannot write " + path, e);
        }
    }
}
