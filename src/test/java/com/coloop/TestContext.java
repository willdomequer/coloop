package com.coloop;

import java.nio.file.Path;

import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Spring context on a throwaway SQLite file and COLOOP_HOME (never the user's real state directory). */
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
