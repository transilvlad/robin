package com.mimecast.robin.auth;

import com.mimecast.robin.main.Config;
import com.mimecast.robin.sasl.SqlAuthProvider;
import com.mimecast.robin.sasl.SqlUserLookup;
import com.mimecast.robin.util.LogThrottle;
import com.zaxxer.hikari.HikariDataSource;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * SqlAuthManager holds shared instances of SqlAuthProvider and SqlUserLookup
 * backed by the shared HikariDataSource. This avoids creating pools per request
 * and centralizes lifecycle management.
 */
public final class SqlAuthManager {
    private static final Logger log = LogManager.getLogger(SqlAuthManager.class);

    private static volatile SqlAuthProvider authProvider;
    private static volatile SqlUserLookup userLookup;

    // How often AUTH failing on the database is logged, as every AUTH meets it while it lasts.
    private static final LogThrottle UNAVAILABLE_LOG = new LogThrottle(Duration.ofMinutes(1));

    private SqlAuthManager() {
        // static utility
    }

    /**
     * Makes the shared provider and lookup, after checking their queries against the database.
     * <p>A database that does not answer, or refuses the connection, does not stop the node from
     * starting: the queries are then not checked, and AUTH is answered with a temporary failure until
     * it answers. A query the database refuses is a configuration error, and stops startup.
     *
     * @param ds Shared data source.
     * @throws IllegalStateException If a required query is missing or the database refuses one.
     */
    public static synchronized void init(HikariDataSource ds) {
        if (authProvider != null || userLookup != null) return;
        try {
            var dovecot = Config.getServer().getDovecot();
            String authQuery = dovecot.getAuthSqlPasswordQuery();
            if (authQuery == null || authQuery.isBlank()) {
                authQuery = SqlAuthProvider.DEFAULT_AUTH_QUERY;
            }
            String userQuery = dovecot.getAuthSqlUserQuery();
            String domainQuery = dovecot.getAuthSqlDomainQuery();
            String aliasQuery = dovecot.getAuthSqlAliasQuery();
            if (dovecot.isUserLookup() && (userQuery == null || userQuery.isBlank())) {
                throw new SQLException("SQL user lookup requires a non-empty userQuery");
            }
            List<String> queries = new ArrayList<>(List.of(authQuery));
            if (dovecot.isUserLookup()) {
                queries.addAll(Arrays.asList(userQuery, domainQuery, aliasQuery));
            }
            if (com.mimecast.robin.sasl.RecipientDirectory.isEnabled()) {
                queries.addAll(List.of(com.mimecast.robin.sasl.RecipientDirectory.DOMAIN_QUERY,
                        com.mimecast.robin.sasl.RecipientDirectory.ALIAS_QUERY,
                        com.mimecast.robin.sasl.RecipientDirectory.MAILBOX_QUERY));
            }
            validateQueries(ds, queries);
            SqlAuthProvider provider = new SqlAuthProvider(ds, authQuery);
            SqlUserLookup lookup = new SqlUserLookup(ds, userQuery, domainQuery, aliasQuery);
            authProvider = provider;
            userLookup = lookup;
            log.info("SqlAuthManager initialized with shared datasource");
        } catch (SQLException e) {
            log.error("Failed to initialize SqlAuthManager: {}", e.getMessage());
            throw new IllegalStateException("Required SQL authentication queries are unavailable", e);
        }
    }

    private static void validateQueries(HikariDataSource ds, List<String> queries) throws SQLException {
        Connection connection;
        try {
            connection = ds.getConnection();
        } catch (SQLException e) {
            if (hasSqlState(e, "28")) {
                log.error("SQL authentication database refused its credentials; check authSql user and password. "
                        + "Its queries are not checked, and AUTH gets a temporary failure until it accepts them: {}",
                        ExceptionUtils.getRootCauseMessage(e));
            } else {
                log.warn("SQL authentication database unavailable; its queries are not checked, and AUTH gets a temporary failure until it answers: {}",
                        ExceptionUtils.getRootCauseMessage(e));
            }
            return;
        }
        try (connection) {
            for (String query : queries) {
                validateQuery(connection, query);
            }
        } catch (SQLException e) {
            if (!isConnectionFailure(e)) {
                throw e;
            }
            log.warn("SQL authentication database lost while its queries were checked; AUTH gets a temporary failure until it answers: {}",
                    e.getMessage());
        }
    }

    // SQLSTATE class 08 is a connection exception: the database went away, not the query.
    private static boolean isConnectionFailure(SQLException e) {
        return e.getSQLState() != null && e.getSQLState().startsWith("08");
    }

    // SQLSTATE class 28 is an invalid authorization: the database refused the user or password. The
    // pool reports it as a connection timeout, caused by the driver's refusal. Class 42 is a syntax
    // error or access rule violation: the database refused the query.
    private static boolean hasSqlState(Throwable e, String sqlStateClass) {
        for (Throwable cause : ExceptionUtils.getThrowableList(e)) {
            if (cause instanceof SQLException sql && sql.getSQLState() != null
                    && sql.getSQLState().startsWith(sqlStateClass)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Logs that AUTH could not use the database, at ERROR at most once a minute, naming the
     * credentials when the database refused them, and the queries when it refused one: they are not
     * checked at a start the database was down for.
     *
     * @param e Failure of the AUTH.
     */
    public static void logUnavailable(Exception e) {
        boolean query = hasSqlState(e, "42");
        boolean due = UNAVAILABLE_LOG.due(query ? "query" : "unavailable");
        String reason = ExceptionUtils.getRootCauseMessage(e);
        if (!due) {
            log.debug("SQL authentication unavailable: {}", reason);
        } else if (query) {
            log.error("SQL authentication database refused a query; check the authSql queries. "
                    + "AUTH gets a temporary failure until they are corrected: {}", reason);
        } else if (hasSqlState(e, "28")) {
            log.error("SQL authentication database refused its credentials; check authSql user and password. "
                    + "AUTH gets a temporary failure until it accepts them: {}", reason);
        } else {
            log.error("SQL authentication database unavailable; AUTH gets a temporary failure until it answers: {}", reason);
        }
    }

    private static void validateQuery(Connection connection, String query) throws SQLException {
        if (query == null || query.isBlank()) {
            return;
        }
        try (var statement = connection.prepareStatement(query)) {
            int parameters = statement.getParameterMetaData().getParameterCount();
            for (int i = 1; i <= parameters; i++) {
                statement.setString(i, null);
            }
            statement.setMaxRows(1);
            try (var result = statement.executeQuery()) {
                result.getMetaData();
            }
        }
    }

    public static SqlAuthProvider getAuthProvider() {
        return authProvider;
    }

    public static SqlUserLookup getUserLookup() {
        return userLookup;
    }

    public static synchronized void close() {
        UNAVAILABLE_LOG.clear();
        try {
            if (authProvider != null) {
                authProvider.close();
                authProvider = null;
            }
        } catch (Exception e) {
            log.warn("Error closing SqlAuthProvider: {}", e.getMessage());
        }
        try {
            if (userLookup != null) {
                userLookup.close();
                userLookup = null;
            }
        } catch (Exception e) {
            log.warn("Error closing SqlUserLookup: {}", e.getMessage());
        }
        log.info("SqlAuthManager closed");
    }
}
