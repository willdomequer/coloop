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
 * 状态目录下的 SQLite {@code state.db}。连接池恰好只有一个连接：每个线程（或事务）独占借用它，
 * 因此语句永不交错，每个进程只有一个写者（即 Python 版的加锁模型）；WAL + busy_timeout 让 CLI 和 gateway
 * 可以共享该文件。{@code coloop.db} 可覆盖路径（用于测试）。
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
