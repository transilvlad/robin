package com.mimecast.robin.queue;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.sql.DriverManager;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * The claim fencing of {@link QueueClaimFencingTest}, and the dead item removal of
 * {@link QueueDeadRetentionTest}, on PostgreSQL and MariaDB queue tables.
 */
@Tag("integration")
@Tag("suite")
class SqlQueueClaimFencingIntegrationTest {

    @Test
    void postgresDiscardsOutcomesOfExpiredClaims() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.jdbcUrl");
        assertNotNull(jdbcUrl, "Supply the isolated integration database URL");
        String table = table();
        assertFencesClaims(jdbcUrl, table, new QueuePgSQL<>(new SQLQueueDatabase.DBConfig(jdbcUrl, "robin", "robin", table, 1)));
    }

    @Test
    void mariaDbDiscardsOutcomesOfExpiredClaims() throws Exception {
        String jdbcUrl = System.getProperty("robin.integration.mariadbJdbcUrl");
        Assumptions.assumeTrue(jdbcUrl != null, "Supply robin.integration.mariadbJdbcUrl to test MariaDB");
        String table = table();
        assertFencesClaims(jdbcUrl, table, new QueueMariaDB<>(new SQLQueueDatabase.DBConfig(jdbcUrl, "robin", "robin", table, 1)));
    }

    private static String table() {
        return "queue_fencing_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private static void assertFencesClaims(String jdbcUrl, String table, SQLQueueDatabase<String> queue) throws Exception {
        try {
            queue.initialize();
            QueueClaimFencingTest.assertDiscardsOutcomesOfExpiredClaims(queue);
            QueueClaimFencingTest.assertExtendsHeldClaims(queue);
            QueueClaimFencingTest.assertPostponesWithoutThePayload(queue);
            QueueDeadRetentionTest.assertPurgesOnlyLongDeadItems(queue);
        } finally {
            queue.close();
            try (var connection = DriverManager.getConnection(jdbcUrl, "robin", "robin");
                 var statement = connection.createStatement()) {
                statement.execute("DROP TABLE IF EXISTS " + table);
            }
        }
    }
}
