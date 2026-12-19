package com.mimecast.robin.queue;

import com.mimecast.robin.config.BasicConfig;
import com.zaxxer.hikari.HikariConfig;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class SqlQueuePoolConfigTest {

    private static HikariConfig pgSQL(Map<String, Object> backend) {
        return new QueuePgSQL<String>(SQLQueueDatabase.DBConfig.of(new BasicConfig(backend),
                "jdbc:postgresql://localhost:5432/robin", "")).poolConfig();
    }

    private static HikariConfig mariaDB(Map<String, Object> backend) {
        return new QueueMariaDB<String>(SQLQueueDatabase.DBConfig.of(new BasicConfig(backend),
                "jdbc:mariadb://localhost:3306/robin", "")).poolConfig();
    }

    @Test
    void aDatabaseThatIsDownFailsFastByDefault() {
        HikariConfig pgSQL = pgSQL(Map.of());
        assertEquals(5000, pgSQL.getConnectionTimeout());
        assertEquals("60", pgSQL.getDataSourceProperties().getProperty("socketTimeout"));

        HikariConfig mariaDB = mariaDB(Map.of());
        assertEquals(5000, mariaDB.getConnectionTimeout());
        assertEquals("60000", mariaDB.getDataSourceProperties().getProperty("socketTimeout"));
    }

    @Test
    void timeoutsFollowTheBackendConfiguration() {
        HikariConfig pgSQL = pgSQL(Map.of("connectionTimeoutMillis", 2000L, "socketTimeoutSeconds", 30L, "maxPoolSize", 4L));
        assertEquals(2000, pgSQL.getConnectionTimeout());
        assertEquals("30", pgSQL.getDataSourceProperties().getProperty("socketTimeout"));
        assertEquals(4, pgSQL.getMaximumPoolSize());

        HikariConfig mariaDB = mariaDB(Map.of("connectionTimeoutMillis", 2000L, "socketTimeoutSeconds", 30L));
        assertEquals(2000, mariaDB.getConnectionTimeout());
        assertEquals("30000", mariaDB.getDataSourceProperties().getProperty("socketTimeout"));
    }

    @Test
    void mariaDbInsertsABatchRowByRow() {
        assertEquals("false", mariaDB(Map.of()).getDataSourceProperties().getProperty("useBulkStmtsForInserts"),
                "A MariaDB logging statements refuses bulk inserts");
    }

    @Test
    void aZeroSocketTimeoutLeavesTheDriverDefaultAndTheWaitHasAFloor() {
        HikariConfig pgSQL = pgSQL(Map.of("connectionTimeoutMillis", 0L, "socketTimeoutSeconds", 0L));
        assertEquals(250, pgSQL.getConnectionTimeout(), "Hikari refuses less than 250 ms");
        assertFalse(pgSQL.getDataSourceProperties().containsKey("socketTimeout"));
    }
}
