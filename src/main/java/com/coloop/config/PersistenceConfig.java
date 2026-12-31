package com.coloop.config;

import java.nio.file.Path;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.sqlite.SQLiteConfig;

import com.coloop.common.ColoopHome;

/**
 * SQLite {@code state.db} in the state directory. One shared connection = single writer (the Python edition's
 * locking model); WAL lets the CLI read while a gateway writes. {@code coloop.db} overrides the path (tests).
 */
@Configuration
public class PersistenceConfig {
    @Bean
    public ColoopConfig coloopConfig() {
        return ConfigService.load();
    }

    @Bean(destroyMethod = "destroy")
    public SingleConnectionDataSource dataSource(@Value("${coloop.db:}") String dbOverride) {
        Path db = dbOverride.isBlank() ? ColoopHome.ensure().resolve("state.db") : Path.of(dbOverride);
        if (!dbOverride.isBlank() && db.getParent() != null) {
            db.getParent().toFile().mkdirs();
        }
        SQLiteConfig cfg = new SQLiteConfig();
        cfg.enforceForeignKeys(true);
        cfg.setJournalMode(SQLiteConfig.JournalMode.WAL);
        cfg.setBusyTimeout(5000);
        cfg.setSynchronous(SQLiteConfig.SynchronousMode.NORMAL);
        SingleConnectionDataSource ds = new SingleConnectionDataSource();
        ds.setDriverClassName("org.sqlite.JDBC");
        ds.setUrl("jdbc:sqlite:" + db.toAbsolutePath());
        ds.setConnectionProperties(cfg.toProperties());
        ds.setSuppressClose(true);
        return ds;
    }

    @Bean
    public PlatformTransactionManager transactionManager(DataSource dataSource) {
        return new DataSourceTransactionManager(dataSource);
    }

    @Bean
    public TransactionTemplate transactionTemplate(PlatformTransactionManager tm) {
        return new TransactionTemplate(tm);
    }
}
