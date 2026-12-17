package com.mimecast.robin.queue;

import com.mimecast.robin.main.Factories;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for the queue database factory system.
 * <p>Tests use in-memory database when no persistent backend is configured.
 */
@Isolated
class QueueDatabaseFactoryTest {

    private PersistentQueue<RelaySession> queue;

    @AfterEach
    void tearDown() {
        if (queue != null) {
            try {
                queue.clear();
                queue.close();
            } catch (Exception ignored) {
            }
        }
        Factories.setQueueDatabase(null);
    }

    @Test
    void aNodeIdTheQueueIgnoresIsExplained() {
        InMemoryQueueDatabase<RelaySession> inMemory = new InMemoryQueueDatabase<>();
        assertNull(QueueFactory.ignoredNodeId("", inMemory));
        assertNull(QueueFactory.ignoredNodeId(null, inMemory));
        assertEquals("queue.nodeId node-a is ignored by the InMemory queue: this queue belongs to one node;"
                + " only MariaDB and PostgreSQL queues are shared between nodes",
                QueueFactory.ignoredNodeId(" node-a ", inMemory));
        assertEquals("queue.nodeId node-a is ignored by the Redis queue: give each node its own queueRedis.queueKey instead",
                QueueFactory.ignoredNodeId("node-a", new RedisQueueDatabase<RelaySession>()));
        assertNull(QueueFactory.ignoredNodeId("node-a", new NodeOwnedQueueDatabase("node-a")),
                "A queue that uses the node ID is not warned about");
    }

    @Test
    void aMissingNodeIdOnASharedTableIsExplained() {
        assertEquals("Neither ROBIN_NODE_ID nor queue.nodeId is set, but other nodes own rows of this PostgreSQL queue:"
                        + " the rows this node queues have no owner, so other nodes may claim them though their message"
                        + " files are only here; give every node sharing the queue its own node ID",
                QueueFactory.missingNodeId(sqlQueue(null, true)));
        assertNull(QueueFactory.missingNodeId(sqlQueue(null, false)), "A table no node owns rows of is not shared");
        assertNull(QueueFactory.missingNodeId(sqlQueue("node-a", true)), "A node with an ID owns its rows");
        assertNull(QueueFactory.missingNodeId(new InMemoryQueueDatabase<RelaySession>()),
                "A queue that does not record owners is not checked");
    }

    private static SQLQueueDatabase<RelaySession> sqlQueue(String nodeId, boolean nodeOwnedRows) {
        return new SQLQueueDatabase<>(new SQLQueueDatabase.DBConfig("jdbc:postgresql://localhost:5432/robin", "robin", "",
                "queue", 1, nodeId)) {
            @Override
            protected String getDatabaseType() {
                return "PostgreSQL";
            }

            @Override
            protected String getCreateTableSQL() {
                return "SELECT 1";
            }

            @Override
            public boolean hasNodeOwnedRows() {
                return nodeOwnedRows;
            }
        };
    }

    @Test
    void testDefaultInMemoryImplementation() {
        queue = PersistentQueue.getInstance();
        queue.clear();

        assertNotNull(queue);
        assertTrue(queue.isEmpty());
        assertEquals(0, queue.size());
    }

    @Test
    void testInMemoryImplementation() {
        Factories.setQueueDatabase(() -> {
            InMemoryQueueDatabase<RelaySession> db = new InMemoryQueueDatabase<>();
            db.initialize();
            return db;
        });

        queue = PersistentQueue.getInstance();
        RelaySession testSession = new RelaySession(null);

        queue.enqueue(testSession);
        assertFalse(queue.isEmpty());
        assertEquals(1, queue.size());

        QueuePage<RelaySession> page = queue.list(0, 10, QueueListFilter.activeOnly());
        assertEquals(1, page.total());
        assertEquals(1, page.items().size());

        long now = Instant.now().getEpochSecond();
        var claimed = queue.claimReady(1, now, "test", now + 60);
        assertEquals(1, claimed.size());
        assertTrue(queue.acknowledge(claimed.getFirst().getUid()));
        assertTrue(queue.isEmpty());
    }

    @Test
    void testFactoryResetBehavior() {
        Factories.setQueueDatabase(() -> {
            InMemoryQueueDatabase<RelaySession> db = new InMemoryQueueDatabase<>();
            db.initialize();
            return db;
        });

        queue = PersistentQueue.getInstance();
        queue.enqueue(new RelaySession(null));
        assertEquals(1, queue.size());
        queue.close();
        queue = null;

        Factories.setQueueDatabase(null);

        queue = PersistentQueue.getInstance();
        queue.clear();

        assertNotNull(queue);
        assertTrue(queue.isEmpty());
    }

    @Test
    void testListFunctionality() {
        Factories.setQueueDatabase(() -> {
            InMemoryQueueDatabase<RelaySession> db = new InMemoryQueueDatabase<>();
            db.initialize();
            return db;
        });

        queue = PersistentQueue.getInstance();
        queue.enqueue(new RelaySession(null));
        queue.enqueue(new RelaySession(null));

        QueuePage<RelaySession> page = queue.list(0, 10, QueueListFilter.activeOnly());

        assertEquals(2, page.total());
        assertEquals(2, page.items().size());
        assertEquals(2, queue.size());
        assertFalse(queue.isEmpty());
    }
}
