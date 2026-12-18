package com.mimecast.robin.db;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.mimecast.robin.main.Config;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * SharedDataSource provides a lazily-initialized HikariDataSource singleton based on
 * the Dovecot SQL configuration in `cfg/dovecot.json5` (authSql section).
 *
 * Usage: call SharedDataSource.getDataSource() to obtain the shared HikariDataSource.
 * Call SharedDataSource.close() on shutdown to release resources.
 */
public final class SharedDataSource {
    private static final Logger log = LogManager.getLogger(SharedDataSource.class);
    private static final Map<String, HikariDataSource> DATA_SOURCES = new LinkedHashMap<>();
    private static final String DEFAULT_POOL = "RobinSharedPool";

    private SharedDataSource() {
        // static utility
    }

    /**
     * Gets or creates the shared pool of the authSql database.
     * <p>The pool starts without connecting, so while the database is down each caller waits for a
     * connection only up to the connection timeout, on its own, rather than behind the others' attempts
     * to create the pool. Startup checks the database itself when SQL authentication requires it.
     * <p>The authSql settings are read only to create the pool, not on every call.
     *
     * @return Shared pool.
     */
    public static synchronized HikariDataSource getDataSource() {
        HikariDataSource existing = DATA_SOURCES.get(DEFAULT_POOL);
        if (existing != null) {
            return existing;
        }
        var dovecot = Config.getServer().getDovecot();
        return getDataSource(
                DEFAULT_POOL,
                dovecot.getAuthSqlJdbcUrl(),
                dovecot.getAuthSqlUser(),
                dovecot.getAuthSqlPassword(),
                dovecot.getAuthSqlMaxPoolSize(),
                dovecot.getAuthSqlConnectionTimeoutMillis(),
                -1,
                Math.toIntExact(dovecot.getAuthSqlSocketTimeoutSeconds())
        );
    }

    /**
     * Gets or creates a named shared Hikari pool.
     */
    public static synchronized HikariDataSource getDataSource(String poolName, String jdbcUrl,
                                                               String user, String password, int maxPoolSize) {
        return getDataSource(poolName, jdbcUrl, user, password, maxPoolSize, 30000, 1);
    }

    /**
     * Gets or creates a named shared Hikari pool with explicit startup and borrow timeouts.
     */
    public static synchronized HikariDataSource getDataSource(String poolName, String jdbcUrl,
                                                               String user, String password, int maxPoolSize,
                                                               long connectionTimeoutMillis,
                                                               long initializationFailTimeoutMillis) {
        return getDataSource(poolName, jdbcUrl, user, password, maxPoolSize, connectionTimeoutMillis,
                initializationFailTimeoutMillis, 0);
    }

    /**
     * Gets or creates a named shared Hikari pool with explicit startup, borrow and socket timeouts.
     * <p>The socket timeout makes a query to a database that stops answering fail instead of waiting
     * for the operating system to give up on the connection.
     *
     * @param socketTimeoutSeconds Socket timeout in seconds, or 0 to leave the driver's default.
     */
    public static synchronized HikariDataSource getDataSource(String poolName, String jdbcUrl,
                                                               String user, String password, int maxPoolSize,
                                                               long connectionTimeoutMillis,
                                                               long initializationFailTimeoutMillis,
                                                               int socketTimeoutSeconds) {
        String name = poolName == null || poolName.isBlank() ? DEFAULT_POOL : poolName;
        HikariDataSource existing = DATA_SOURCES.get(name);
        if (existing != null) {
            return existing;
        }

        try {
            HikariConfig cfg = poolConfig(name, jdbcUrl, user, password, maxPoolSize, connectionTimeoutMillis,
                    initializationFailTimeoutMillis, socketTimeoutSeconds);

            HikariDataSource dataSource = new HikariDataSource(cfg);
            DATA_SOURCES.put(name, dataSource);
            log.info("Initialized shared HikariDataSource: pool={}, jdbcUrl={}", name, jdbcUrl);
            return dataSource;
        } catch (Exception e) {
            log.error("Failed to initialize shared datasource {}: {}", name, e.getMessage());
            throw e;
        }
    }

    /**
     * Builds a pool's configuration, for the shared pools and the pools of other lookups alike.
     *
     * @param socketTimeoutSeconds Socket timeout in seconds, or 0 to leave the driver's default.
     */
    public static HikariConfig poolConfig(String name, String jdbcUrl, String user, String password, int maxPoolSize,
                                   long connectionTimeoutMillis, long initializationFailTimeoutMillis,
                                   int socketTimeoutSeconds) {
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(jdbcUrl);
        cfg.setUsername(user);
        cfg.setPassword(password);
        cfg.setMaximumPoolSize(Math.max(1, maxPoolSize));
        // Open connections as lookups need them, as the queue pool does, so idle nodes do not
        // hold a full pool each on a database many nodes share.
        cfg.setMinimumIdle(1);
        cfg.setConnectionTimeout(Math.max(250, connectionTimeoutMillis));
        cfg.setInitializationFailTimeout(initializationFailTimeoutMillis);
        cfg.setPoolName(name);
        if (socketTimeoutSeconds > 0) {
            setSocketTimeout(cfg, jdbcUrl, socketTimeoutSeconds);
        }
        return cfg;
    }

    /**
     * Sets the driver's socket timeout; each driver names and scales it differently.
     */
    private static void setSocketTimeout(HikariConfig cfg, String jdbcUrl, int seconds) {
        String url = jdbcUrl == null ? "" : jdbcUrl.toLowerCase(Locale.ROOT);
        if (url.startsWith("jdbc:postgresql:")) {
            // The PostgreSQL driver takes seconds.
            cfg.addDataSourceProperty("socketTimeout", String.valueOf(seconds));
        } else if (url.startsWith("jdbc:mariadb:") || url.startsWith("jdbc:mysql:")) {
            // The MariaDB and MySQL drivers take milliseconds.
            cfg.addDataSourceProperty("socketTimeout", String.valueOf(seconds * 1000L));
        } else {
            log.warn("No socket timeout set for {}: unknown driver", cfg.getPoolName());
        }
    }

    public static synchronized void close() {
        for (Map.Entry<String, HikariDataSource> entry : DATA_SOURCES.entrySet()) {
            try {
                entry.getValue().close();
                log.info("Closed shared HikariDataSource: {}", entry.getKey());
            } catch (Exception e) {
                log.warn("Error closing shared DataSource {}: {}", entry.getKey(), e.getMessage());
            }
        }
        DATA_SOURCES.clear();
    }
}
