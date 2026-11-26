package com.app.vaazar.shared.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.datasource.AbstractDataSource;

import javax.sql.DataSource;
import java.net.URI;
import java.sql.Connection;
import java.sql.SQLException;

@Configuration
public class CloudDataSourceConfig {

    private static final Logger log = LoggerFactory.getLogger(CloudDataSourceConfig.class);

    @Bean
    @Primary
    public DataSource dataSource(
            @Value("${spring.datasource.url:jdbc:postgresql://localhost:5432/vaazar}") String url,
            @Value("${spring.datasource.username:vaazar}") String username,
            @Value("${spring.datasource.password:vaazar}") String password,
            @Value("${DATABASE_URL:}") String databaseUrl,
            @Value("${DATABASE_URL_BACKUP:}") String databaseUrlBackup) {

        HikariDataSource primaryDs = createDataSource(databaseUrl, url, username, password, "HikariPool-Primary");

        if (databaseUrlBackup != null && !databaseUrlBackup.isBlank() &&
            (databaseUrlBackup.startsWith("postgres://") || databaseUrlBackup.startsWith("postgresql://"))) {

            log.info("Detected secondary backup database configuration (DATABASE_URL_BACKUP). Initializing Resilient Failover Pool...");
            HikariDataSource backupDs = createDataSource(databaseUrlBackup, url, username, password, "HikariPool-Backup-Standby");

            // Pre-migrate backup database so it has all schemas and tables ready
            try {
                org.flywaydb.core.Flyway.configure()
                        .dataSource(backupDs)
                        .baselineOnMigrate(true)
                        .load()
                        .migrate();
                log.info("Backup database successfully synchronized and pre-migrated with Flyway!");
            } catch (Exception e) {
                log.warn("Could not pre-migrate backup database with Flyway (will retry on failover): {}", e.getMessage());
            }

            return new ResilientFailoverDataSource(primaryDs, backupDs);
        }

        return primaryDs;
    }

    private HikariDataSource createDataSource(String dbUrl, String fallbackUrl, String fallbackUser, String fallbackPass, String poolName) {
        HikariConfig config = new HikariConfig();
        config.setPoolName(poolName);
        config.setDriverClassName("org.postgresql.Driver");
        config.setConnectionTimeout(6000); // 6s fast timeout for seamless failover
        config.setValidationTimeout(3000);
        config.setInitializationFailTimeout(-1); // Allow resilient startup even if a node is offline

        if (dbUrl != null && !dbUrl.isBlank()) {
            dbUrl = dbUrl.trim();
            if (dbUrl.startsWith("\"") && dbUrl.endsWith("\"") && dbUrl.length() > 2) {
                dbUrl = dbUrl.substring(1, dbUrl.length() - 1).trim();
            }

            if (dbUrl.startsWith("jdbc:postgresql://") || dbUrl.startsWith("jdbc:postgres://")) {
                config.setJdbcUrl(dbUrl);
                log.info("Configured {} with direct JDBC URL", poolName);
            } else if (dbUrl.startsWith("postgres://") || dbUrl.startsWith("postgresql://")) {
                try {
                    URI uri = new URI(dbUrl);
                    String host = uri.getHost();
                    int port = uri.getPort() > 0 ? uri.getPort() : 5432;
                    String path = uri.getPath();
                    String dbName = (path != null && path.startsWith("/")) ? path.substring(1) : path;

                    String jdbcUrl = "jdbc:postgresql://" + host + ":" + port + "/" + dbName;
                    if (uri.getQuery() != null && !uri.getQuery().isBlank()) {
                        jdbcUrl += "?" + uri.getQuery();
                    } else if (host != null && !host.equals("localhost") && !host.equals("127.0.0.1")) {
                        jdbcUrl += "?sslmode=require";
                    }
                    config.setJdbcUrl(jdbcUrl);

                    if (uri.getUserInfo() != null) {
                        String[] userInfoParts = uri.getUserInfo().split(":", 2);
                        config.setUsername(userInfoParts[0]);
                        if (userInfoParts.length > 1) {
                            config.setPassword(userInfoParts[1]);
                        }
                    }
                    log.info("Configured {} with host: {}, database: {}", poolName, host, dbName);
                } catch (Exception e) {
                    log.error("Failed to parse DB URL for {}, falling back to default properties: {}", poolName, e.getMessage());
                    config.setJdbcUrl(fallbackUrl);
                    config.setUsername(fallbackUser);
                    config.setPassword(fallbackPass);
                }
            } else {
                config.setJdbcUrl(fallbackUrl);
                config.setUsername(fallbackUser);
                config.setPassword(fallbackPass);
            }
        } else {
            config.setJdbcUrl(fallbackUrl);
            config.setUsername(fallbackUser);
            config.setPassword(fallbackPass);
        }

        return new HikariDataSource(config);
    }

    @Bean
    public static org.springframework.beans.factory.config.BeanPostProcessor flywayRepairPostProcessor() {
        return new org.springframework.beans.factory.config.BeanPostProcessor() {
            @Override
            public Object postProcessBeforeInitialization(Object bean, String beanName) {
                if (bean instanceof org.flywaydb.core.Flyway flyway) {
                    try {
                        flyway.repair();
                    } catch (Exception ignored) {
                    }
                }
                return bean;
            }
        };
    }

    /**
     * Resilient DataSource that routes connections to the Primary database (Supabase),
     * and automatically fails over to the Backup database (Neon) if the primary is unreachable.
     */
    public static class ResilientFailoverDataSource extends AbstractDataSource {

        private final HikariDataSource primary;
        private final HikariDataSource backup;
        private volatile long primaryDownUntil = 0L;
        private static final long RETRY_INTERVAL_MS = 30_000L; // 30 seconds cooldown before testing primary again

        public ResilientFailoverDataSource(HikariDataSource primary, HikariDataSource backup) {
            this.primary = primary;
            this.backup = backup;
        }

        @Override
        public Connection getConnection() throws SQLException {
            return routeConnection(null, null);
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return routeConnection(username, password);
        }

        private Connection routeConnection(String username, String password) throws SQLException {
            long now = System.currentTimeMillis();

            if (backup != null && now < primaryDownUntil) {
                // Primary is marked as down during cooldown; route directly to backup
                return getTargetConnection(backup, username, password);
            }

            try {
                Connection conn = getTargetConnection(primary, username, password);
                if (primaryDownUntil != 0L) {
                    log.info("PRIMARY DATABASE RECOVERED! Traffic routed back to primary database.");
                    primaryDownUntil = 0L;
                }
                return conn;
            } catch (SQLException e) {
                if (backup != null) {
                    primaryDownUntil = System.currentTimeMillis() + RETRY_INTERVAL_MS;
                    log.warn("PRIMARY DATABASE UNAVAILABLE ({}). FAILOVER ACTIVE: Automatically routing connection to BACKUP DATABASE.", e.getMessage());
                    return getTargetConnection(backup, username, password);
                }
                throw e;
            }
        }

        private Connection getTargetConnection(HikariDataSource ds, String username, String password) throws SQLException {
            if (username != null && password != null) {
                return ds.getConnection(username, password);
            }
            return ds.getConnection();
        }
    }
}
