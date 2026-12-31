package com.coloop;

import java.nio.file.Path;

import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** 基于临时 SQLite 文件和临时 COLOOP_HOME 的 Spring 上下文（绝不使用用户真实的状态目录）。 */
@SpringBootTest
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public abstract class TestContext {
    @TempDir
    static Path home;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        System.setProperty("coloop.home", home.toString());
        r.add("coloop.db", () -> home.resolve("state.db").toString());
    }
}
