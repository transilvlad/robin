package com.mimecast.robin.queue;

import com.mimecast.robin.config.BasicConfig;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SqlQueueObjectNameTest {

    private static final String LONG_TABLE = "queue_" + "a".repeat(54);

    @Test
    void aNameThatFitsIsUnchanged() {
        assertEquals("queue_owner_due_idx", SQLQueueDatabase.objectName("queue", "_owner_due_idx", 63));
        String fits = "q".repeat(50) + "_owner_due_idx";
        assertEquals(64, fits.length());
        assertEquals(fits, SQLQueueDatabase.objectName("q".repeat(50), "_owner_due_idx", 64));
    }

    @Test
    void aLongerNameKeepsItsSuffixAndAHashOfTheWholeName() {
        String name = SQLQueueDatabase.objectName(LONG_TABLE, "_owner_due_idx", 63);

        assertEquals(63, name.length());
        assertTrue(name.matches("queue_a+_[0-9a-f]{8}_owner_due_idx"), name);
        assertEquals(name, SQLQueueDatabase.objectName(LONG_TABLE, "_owner_due_idx", 63), "The same at every start");
        assertEquals(LONG_TABLE.substring(0, 40) + "_" + HexFormat.of().toHexDigits((LONG_TABLE + "_owner_due_idx").hashCode())
                + "_owner_due_idx", name);
    }

    @Test
    void tablesNamedAlikeUpToTheCutGetDistinctNames() {
        assertNotEquals(SQLQueueDatabase.objectName(LONG_TABLE + "1", "_info", 64),
                SQLQueueDatabase.objectName(LONG_TABLE + "2", "_info", 64));
    }

    @Test
    void eachBackendNamesEveryIndexOfATableWithALongNameDistinctlyWithinItsLimit() {
        Map<String, Object> backend = Map.of("tableName", LONG_TABLE);
        assertIndexNames(new QueuePgSQL<String>(SQLQueueDatabase.DBConfig.of(new BasicConfig(backend),
                "jdbc:postgresql://localhost:5432/robin", "")), 63, 6);
        assertIndexNames(new QueueMariaDB<String>(SQLQueueDatabase.DBConfig.of(new BasicConfig(backend),
                "jdbc:mariadb://localhost:3306/robin", "")), 64, 5);
    }

    @Test
    void indexNamesOfTheDefaultTableAreUnchanged() {
        QueuePgSQL<String> pgSQL = new QueuePgSQL<>(SQLQueueDatabase.DBConfig.of(new BasicConfig(Map.of()),
                "jdbc:postgresql://localhost:5432/robin", ""));
        assertEquals(Set.of("queue_state_attempt_idx", "queue_claim_idx", "queue_created_idx", "queue_owner_due_idx",
                "queue_owner_created_idx", "queue_unowned_due_idx"), pgSQL.getCreateIndexSQL().keySet());
        assertEquals("queue_info", pgSQL.tableObjectName("_info"));
    }

    private static void assertIndexNames(SQLQueueDatabase<String> queue, int maxLength, int count) {
        Set<String> names = new HashSet<>(queue.getCreateIndexSQL().keySet());
        names.add(queue.tableObjectName("_info"));
        assertEquals(count + 1, names.size(), "Each has its own name: " + names);
        names.forEach(name -> assertTrue(name.length() <= maxLength, name));
    }
}
