package com.mimecast.robin.queue;

import com.mimecast.robin.metrics.MetricsRegistry;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for the IDs queues report, which tell nodes sharing a queue from nodes running their own.
 */
@Isolated
class QueueIdTest {

    @TempDir
    Path directory;

    @AfterEach
    void forgetTheRegistry() {
        MetricsRegistry.register(null, null);
    }

    @Test
    void anInMemoryQueueKeepsOneIdForItsLife() {
        InMemoryQueueDatabase<String> queue = new InMemoryQueueDatabase<>();
        String id = queue.getQueueId();

        assertNotNull(id);
        queue.clear();
        assertEquals(id, queue.getQueueId());
        assertNotEquals(id, new InMemoryQueueDatabase<String>().getQueueId(), "Each in-memory queue is its own");
    }

    @Test
    void aMapDbQueueKeepsItsIdInItsFile() {
        Path file = directory.resolve("relay-queue.db");
        MapDBQueueDatabase<String> queue = new MapDBQueueDatabase<>(file.toFile(), 1);
        queue.initialize();
        String id = queue.getQueueId();
        queue.enqueue(QueueItem.ready("queued"));
        queue.clear();
        assertEquals(id, queue.getQueueId(), "Clearing the queue keeps its ID");
        queue.close();
        assertNull(queue.getQueueId(), "A closed queue reads no ID");

        MapDBQueueDatabase<String> reopened = new MapDBQueueDatabase<>(file.toFile(), 1);
        reopened.initialize();
        try {
            assertNotNull(id);
            assertEquals(id, reopened.getQueueId(), "The ID survives a restart");
        } finally {
            reopened.close();
        }

        MapDBQueueDatabase<String> other = new MapDBQueueDatabase<>(directory.resolve("other-queue.db").toFile(), 1);
        other.initialize();
        try {
            assertNotEquals(id, other.getQueueId(), "Another queue file is another queue");
        } finally {
            other.close();
        }
    }

    @Test
    void housekeepingGaugesTheQueueIdWithItsRows() {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        MetricsRegistry.register(registry, null);
        InMemoryQueueDatabase<RelaySession> database = new InMemoryQueueDatabase<>();

        RelayQueueService.reportQueue(new PersistentQueue<>(database));

        assertEquals(1.0, registry.get("robin.queue.info").tag("queue", database.getQueueId()).gauge().value());
        assertEquals(0.0, registry.get("robin.queue.rows").tag("node", "none").tag("state", "ready").gauge().value());
    }

    @Test
    void housekeepingGaugesTheQueueIdWhenTheRowsCannotBeCounted() {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        MetricsRegistry.register(registry, null);
        InMemoryQueueDatabase<RelaySession> database = new InMemoryQueueDatabase<>() {
            @Override
            public List<QueueOwnerCount> countByOwner() {
                throw new IllegalStateException("queue database down");
            }
        };

        assertDoesNotThrow(() -> RelayQueueService.reportQueue(new PersistentQueue<>(database)));
        assertEquals(1.0, registry.get("robin.queue.info").tag("queue", database.getQueueId()).gauge().value());
    }
}
