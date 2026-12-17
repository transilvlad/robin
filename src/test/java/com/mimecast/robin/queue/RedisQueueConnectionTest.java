package com.mimecast.robin.queue;

import org.junit.jupiter.api.Test;

import java.net.ServerSocket;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A Redis queue that cannot be reached fails within its timeout instead of holding the node.
 */
class RedisQueueConnectionTest {

    @Test
    void aRedisThatDoesNotAnswerFailsStartupWithinItsTimeout() throws Exception {
        // Connections complete in the backlog, and nothing ever answers them.
        try (ServerSocket hung = new ServerSocket(0)) {
            Map<String, Object> config = Map.of("host", "127.0.0.1", "port", hung.getLocalPort(), "timeoutMillis", 300);
            // A first attempt loads the Redis client's classes, which on a loaded machine can take
            // longer than the bound, so only the second is timed.
            RedisQueueDatabase<RelaySession> first = new RedisQueueDatabase<>(config);
            assertThrows(RuntimeException.class, first::initialize);
            first.close();

            RedisQueueDatabase<RelaySession> database = new RedisQueueDatabase<>(config);
            long started = System.nanoTime();
            assertThrows(RuntimeException.class, database::initialize);
            long millis = (System.nanoTime() - started) / 1_000_000;
            assertTrue(millis < 5000, "Gave up after " + millis + " ms");
            database.close();
        }
    }

    @Test
    void aSentinelMasterWithoutSentinelsFailsStartup() {
        RedisQueueDatabase<RelaySession> database = new RedisQueueDatabase<>(Map.of(
                "sentinel", Map.of("master", "robin-queue", "nodes", List.of())));
        RuntimeException e = assertThrows(RuntimeException.class, database::initialize);
        assertInstanceOf(IllegalArgumentException.class, e.getCause());
        assertEquals("queueRedis sentinel.master needs sentinel.nodes", e.getCause().getMessage());
    }
}
