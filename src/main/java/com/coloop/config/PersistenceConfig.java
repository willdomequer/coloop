package com.coloop.config;

import java.nio.file.Path;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.sqlite.SQLiteConfig;

import com.coloop.common.ColoopHome;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

/**
 * SQLite {@code state.db} in the state directory. A pool of exactly one connection: each thread (or transaction)
 * borrows it exclusively, so statements never interleave and there is a single writer per process (the Python
 * edition's locking model); WAL + busy_timeout let the CLI and a gateway share the file. {@code coloop.db} overrides
 * the path (tests).
 */
@Configuration
public class PersistenceConfig {
    @Bean
    public ColoopConfig coloopConfig() {
        return ConfigService.load();
    }

    @Bean(destroyMethod = "close")
    public HikariDataSource dataSource(@Value("${coloop.db:}") String dbOverride) {
        Path db = dbOverride.isBlank() ? ColoopHome.ensure().resolve("state.db") : Path.of(dbOverride);
        if (!dbOverride.isBlank() && db.getParent() != null) {
            db.getParent().toFile().mkdirs();
        }
        SQLiteConfig sqlite = new SQLiteConfig();
        sqlite.enforceForeignKeys(true);
        sqlite.setJournalMode(SQLiteConfig.JournalMode.WAL);
        sqlite.setBusyTimeout(5000);
        sqlite.setSynchronous(SQLiteConfig.SynchronousMode.NORMAL);
        HikariConfig hc = new HikariConfig();
        hc.setPoolName("coloop-sqlite");
        hc.setDriverClassName("org.sqlite.JDBC");
        hc.setJdbcUrl("jdbc:sqlite:" + db.toAbsolutePath());
        hc.setDataSourceProperties(sqlite.toProperties());
        hc.setMaximumPoolSize(1);
        hc.setMinimumIdle(1);
        hc.setConnectionTimeout(60_000);
        return new HikariDataSource(hc);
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
