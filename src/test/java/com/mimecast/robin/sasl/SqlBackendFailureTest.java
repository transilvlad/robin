package com.mimecast.robin.sasl;

import com.mimecast.robin.auth.SqlAuthManager;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Foundation;
import com.zaxxer.hikari.HikariDataSource;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.parallel.Isolated;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
class SqlBackendFailureTest {
    private Map<String, Object> originalConfig;

    @BeforeEach
    void setup() throws Exception {
        Foundation.init("src/test/resources/cfg/");
        originalConfig = new HashMap<>(Config.getServer().getMap());
        Config.getServer().getMap().put("dovecot", new HashMap<>(Map.of(
                "userLookup", false, "authSql", Map.of("passwordQuery", "SELECT password FROM users WHERE email=?"))));
        SqlAuthManager.close();
    }

    @AfterEach
    void cleanup() {
        SqlAuthManager.close();
        Config.getServer().getMap().clear();
        Config.getServer().getMap().putAll(originalConfig);
    }

    private HikariDataSource unavailableDataSource() {
        return new HikariDataSource() {
            @Override
            public Connection getConnection() throws SQLException {
                throw new SQLException("test database unavailable", "08006");
            }
        };
    }

    @Test
    void authOutageIsNotInvalidCredentials() {
        try (var source = unavailableDataSource();
             var auth = new SqlAuthProvider(source, null)) {
            var failure = assertThrows(IllegalStateException.class, () -> auth.authenticate("user@example.test", "test"));
            assertInstanceOf(SQLException.class, failure.getCause());
        }
    }

    @Test
    void directoryOutageIsNotAnUnknownUserDomainOrAlias() {
        try (var source = unavailableDataSource();
             var lookup = new SqlUserLookup(source, "SELECT home,uid,gid,mail FROM users WHERE email=?",
                     "SELECT 1 FROM users WHERE email LIKE ?", "SELECT destination FROM aliases WHERE source=?")) {
            assertThrows(IllegalStateException.class, () -> lookup.lookup("user@example.test"));
            assertThrows(IllegalStateException.class, () -> lookup.isDomainServed("example.test"));
            assertThrows(IllegalStateException.class, () -> lookup.resolveAlias("alias@example.test"));
        }
    }

    // Answers, refusing every query, as for a misconfigured one; counts the connections taken.
    private HikariDataSource refusingDataSource(List<String> prepared, AtomicInteger connections) {
        return new HikariDataSource() {
            @Override
            public Connection getConnection() {
                connections.incrementAndGet();
                return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                        (proxy, method, args) -> switch (method.getName()) {
                            case "prepareStatement" -> {
                                prepared.add((String) args[0]);
                                throw new SQLException("syntax error at or near \"FROM\"", "42601");
                            }
                            case "close" -> null;
                            default -> throw new UnsupportedOperationException(method.getName());
                        });
            }
        };
    }

    @Test
    void startupWithTheDatabaseDownPublishesProvidersThatFailUntilItAnswers() throws Exception {
        Foundation.init("src/test/resources/cfg/");
        SqlAuthManager.close();
        try (var source = unavailableDataSource()) {
            assertDoesNotThrow(() -> SqlAuthManager.init(source));
            assertNotNull(SqlAuthManager.getUserLookup());
            var failure = assertThrows(IllegalStateException.class,
                    () -> SqlAuthManager.getAuthProvider().authenticate("user@example.test", "test"));
            assertInstanceOf(SQLException.class, failure.getCause(), "An outage, not invalid credentials");
        } finally {
            SqlAuthManager.close();
        }
    }

    // Refuses the password, as the pool reports it: a connection timeout caused by the driver's refusal.
    private HikariDataSource refusingCredentialsDataSource() {
        return new HikariDataSource() {
            @Override
            public Connection getConnection() throws SQLException {
                throw new SQLTransientConnectionException("RobinSharedPool - Connection is not available", "28P01",
                        new SQLException("password authentication failed for user \"robin\"", "28P01"));
            }
        };
    }

    // Runs the task, returning what SqlAuthManager logged meanwhile.
    private List<LogEvent> logged(Runnable task) {
        List<LogEvent> events = new CopyOnWriteArrayList<>();
        Logger logger = (Logger) LogManager.getLogger(SqlAuthManager.class);
        AbstractAppender appender = new AbstractAppender("sql-auth-test", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                events.add(event.toImmutable());
            }
        };
        Level previousLevel = logger.getLevel();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.WARN);
        try {
            task.run();
        } finally {
            logger.removeAppender(appender);
            logger.setLevel(previousLevel);
            appender.stop();
        }
        return events;
    }

    @Test
    void startupWithTheDatabaseRefusingItsCredentialsLogsAnErrorNamingThem() throws Exception {
        Foundation.init("src/test/resources/cfg/");
        SqlAuthManager.close();
        try (var source = refusingCredentialsDataSource()) {
            List<LogEvent> events = logged(() -> SqlAuthManager.init(source));
            assertNotNull(SqlAuthManager.getAuthProvider(), "The node starts");
            assertTrue(events.stream().anyMatch(event -> event.getLevel() == Level.ERROR
                    && event.getMessage().getFormattedMessage().contains("check authSql user and password")
                    && event.getMessage().getFormattedMessage().contains("password authentication failed")), events.toString());

            List<LogEvent> down = logged(() -> {
                SqlAuthManager.close();
                try (var unavailable = unavailableDataSource()) {
                    SqlAuthManager.init(unavailable);
                }
            });
            assertTrue(down.stream().allMatch(event -> event.getLevel() == Level.WARN), "A database down is a warning");
            assertFalse(down.isEmpty());
        } finally {
            SqlAuthManager.close();
        }
    }

    @Test
    void anAuthFailingOnTheDatabaseIsLoggedAsAnErrorAtMostOnceAMinute() {
        var refused = new IllegalStateException("SQL authentication unavailable",
                new SQLTransientConnectionException("timed out", "28P01", new SQLException("password authentication failed", "28P01")));
        List<LogEvent> events = logged(() -> {
            SqlAuthManager.logUnavailable(refused);
            SqlAuthManager.logUnavailable(refused);
            SqlAuthManager.logUnavailable(new IllegalStateException("SQL authentication unavailable",
                    new SQLException("database unavailable", "08006")));
        });
        assertEquals(1, events.size(), events.toString());
        assertEquals(Level.ERROR, events.getFirst().getLevel());
        assertTrue(events.getFirst().getMessage().getFormattedMessage().contains("check authSql user and password"));
    }

    @Test
    void anAuthFailingOnItsQueryIsLoggedAsTheQueryNotAsADatabaseThatIsDown() {
        SqlAuthManager.close(); // Clears what was logged within the last minute.
        List<LogEvent> events = logged(() -> SqlAuthManager.logUnavailable(new IllegalStateException(
                "SQL authentication unavailable", new SQLException("column \"pass\" does not exist", "42703"))));

        assertEquals(1, events.size(), events.toString());
        String message = events.getFirst().getMessage().getFormattedMessage();
        assertTrue(message.contains("check the authSql queries") && message.contains("does not exist"), message);
        assertFalse(message.contains("database unavailable"), message);
    }

    @Test
    void startupFailsOnAQueryTheDatabaseRefusesWithoutPublishingProviders() throws Exception {
        Foundation.init("src/test/resources/cfg/");
        SqlAuthManager.close();
        var connections = new AtomicInteger();
        try (var source = refusingDataSource(new ArrayList<>(), connections)) {
            assertThrows(IllegalStateException.class, () -> SqlAuthManager.init(source));
            assertNull(SqlAuthManager.getAuthProvider());
            assertNull(SqlAuthManager.getUserLookup());
            assertEquals(1, connections.get(), "The queries are checked on one connection");
        } finally {
            SqlAuthManager.close();
        }
    }

    @Test
    void startupValidatesTheDefaultPasswordQuery() throws Exception {
        Config.getServer().getDovecot().getMap().put("authSql", Map.of("passwordQuery", ""));
        SqlAuthManager.close();
        List<String> prepared = new ArrayList<>();
        try (var source = refusingDataSource(prepared, new AtomicInteger())) {
            assertThrows(IllegalStateException.class, () -> SqlAuthManager.init(source));
            assertNull(SqlAuthManager.getAuthProvider());
            assertEquals(List.of(SqlAuthProvider.DEFAULT_AUTH_QUERY), prepared);
        } finally {
            SqlAuthManager.close();
        }
    }

    @Test
    void enabledUserLookupRequiresAQuery() {
        Config.getServer().getDovecot().getMap().put("userLookup", true);
        try (var source = new HikariDataSource() {
            @Override
            public Connection getConnection() {
                throw new AssertionError("Empty required query must fail before database access");
            }
        }) {
            Config.getServer().getDovecot().getMap().put("authSql", Map.of("passwordQuery", "", "userQuery", ""));
            assertThrows(IllegalStateException.class, () -> SqlAuthManager.init(source));
        }
    }
}
