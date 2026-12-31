package com.coloop.session.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import javax.sql.DataSource;

import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.coloop.common.Texts;
import com.coloop.session.mapper.MessageMapper;
import com.coloop.session.mapper.SchemaMapper;

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/** Applies {@code db/schema-v*.sql} once each, in order, and creates the FTS5 index (trigram when available). */
@Slf4j
@Service
@RequiredArgsConstructor
public class SchemaService {
    static final int LATEST = 2;
    private static final Set<String> TOKENIZERS = Set.of("trigram", "unicode61", "porter", "ascii");

    private final DataSource dataSource;
    private final SchemaMapper schemaMapper;
    private final MessageMapper messageMapper;
    private final TransactionTemplate tx;
    private final com.coloop.config.ColoopConfig config;

    @PostConstruct
    public void migrate() {
        schemaMapper.createVersionTable();
        int current = schemaMapper.currentVersion();
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        for (int v = current + 1; v <= LATEST; v++) {
            int version = v;
            List<String> statements = statements(read("db/schema-v" + v + ".sql"));
            tx.executeWithoutResult(s -> {
                statements.forEach(jdbc::execute);
                if (version == 1) {
                    createFts();
                }
                schemaMapper.recordVersion(version, Texts.nowIso());
            });
            log.debug("applied schema v{}", v);
        }
    }

    private void createFts() {
        String wanted = config.getStorage().getFtsTokenizer();
        String tok = TOKENIZERS.contains(wanted) && tokenizerSupported(wanted) ? wanted : "unicode61";
        messageMapper.createFts(tok);
    }

    boolean tokenizerSupported(String tokenizer) {
        try {
            messageMapper.probeTokenizer(tokenizer);
            messageMapper.dropProbe();
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static String read(String path) {
        try {
            return new ClassPathResource(path).getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("missing " + path, e);
        }
    }

    static List<String> statements(String sql) {
        List<String> out = new ArrayList<>();
        StringBuilder buf = new StringBuilder();
        for (String line : sql.split("\n")) {
            if (line.strip().startsWith("--")) {
                continue;
            }
            buf.append(line).append('\n');
            if (line.stripTrailing().endsWith(";")) {
                String stmt = buf.toString().strip();
                out.add(stmt.substring(0, stmt.length() - 1));
                buf.setLength(0);
            }
        }
        if (!buf.toString().isBlank()) {
            out.add(buf.toString().strip());
        }
        return out;
    }
}
