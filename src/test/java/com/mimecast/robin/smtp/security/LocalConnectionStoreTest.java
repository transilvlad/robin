package com.mimecast.robin.smtp.security;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for LocalConnectionStore.
 */
class LocalConnectionStoreTest {

    private LocalConnectionStore store;

    @BeforeEach
    void setUp() {
        store = new LocalConnectionStore();
    }

    @AfterEach
    void tearDown() {
        store.shutdown();
    }

    @Test
    void testRecordConnection() {
        store.recordConnection("192.168.1.100");

        assertEquals(1, store.getActiveConnections("192.168.1.100"));
        assertEquals(1, store.getNodeActiveConnections());
    }

    @Test
    void testRecordDisconnection() {
        store.recordConnection("192.168.1.100");
        store.recordDisconnection("192.168.1.100");

        assertEquals(0, store.getActiveConnections("192.168.1.100"));
        assertEquals(0, store.getNodeActiveConnections());
    }

    @Test
    void testMultipleConnectionsSameIp() {
        store.recordConnection("192.168.1.100");
        store.recordConnection("192.168.1.100");
        store.recordConnection("192.168.1.100");

        assertEquals(3, store.getActiveConnections("192.168.1.100"));
        assertEquals(3, store.getNodeActiveConnections());
    }

    @Test
    void testMultipleConnectionsDifferentIps() {
        store.recordConnection("10.0.0.1");
        store.recordConnection("10.0.0.1");
        store.recordConnection("10.0.0.2");
        store.recordConnection("10.0.0.3");

        assertEquals(2, store.getActiveConnections("10.0.0.1"));
        assertEquals(1, store.getActiveConnections("10.0.0.2"));
        assertEquals(1, store.getActiveConnections("10.0.0.3"));
        assertEquals(4, store.getNodeActiveConnections());
    }

    @Test
    void testDisconnectNonExistentConnection() {
        assertDoesNotThrow(() -> store.recordDisconnection("10.0.0.1"));
        assertEquals(0, store.getActiveConnections("10.0.0.1"));
    }

    @Test
    void testGetRecentConnectionCount() {
        for (int i = 0; i < 5; i++) {
            store.recordConnection("10.0.0.1");
        }
        assertEquals(5, store.getRecentConnectionCount("10.0.0.1", 60));
    }

    @Test
    void connectionsStayCountedForAsLongAsTheLongestWindowAskedFor() {
        store.recordConnection("10.0.0.1");
        assertEquals(1, store.getRecentConnectionCount("10.0.0.1", 3600));
        store.recordDisconnection("10.0.0.1");

        store.cleanup(Instant.now().getEpochSecond() + 400);

        assertEquals(1, store.getRecentConnectionCount("10.0.0.1", 3600));
    }

    @Test
    void connectionsOlderThanAnyWindowAskedForAreForgottenWhileTheirIpStaysConnected() {
        store.recordConnection("10.0.0.1");

        store.cleanup(Instant.now().getEpochSecond() + 400);

        assertEquals(0, store.getRecentConnectionCount("10.0.0.1", 3600));
    }

    @Test
    void testGetRecentConnectionCountNoHistory() {
        assertEquals(0, store.getRecentConnectionCount("10.0.0.1", 60));
    }

    @Test
    void testRecordBytesTransferred() {
        assertDoesNotThrow(() -> {
            store.recordBytesTransferred("10.0.0.1", 1024);
            store.recordBytesTransferred("10.0.0.1", 2048);
        });
    }

    @Test
    void testReset() {
        store.recordConnection("10.0.0.1");
        store.recordConnection("10.0.0.2");
        assertEquals(2, store.getNodeActiveConnections());

        store.reset();

        assertEquals(0, store.getNodeActiveConnections());
        assertEquals(0, store.getActiveConnections("10.0.0.1"));
        assertEquals(0, store.getActiveConnections("10.0.0.2"));
    }

    @Test
    void testNullIpHandling() {
        assertDoesNotThrow(() -> store.recordConnection(null));
        assertDoesNotThrow(() -> store.recordDisconnection(null));

        assertEquals(0, store.getActiveConnections(null));
        assertEquals(0, store.getRecentConnectionCount(null, 60));
        assertEquals(0, store.getNodeActiveConnections());
    }

    @Test
    void testDisconnectMoreThanConnected() {
        store.recordConnection("10.0.0.1");
        store.recordConnection("10.0.0.1");

        store.recordDisconnection("10.0.0.1");
        store.recordDisconnection("10.0.0.1");
        store.recordDisconnection("10.0.0.1"); // Extra

        assertTrue(store.getActiveConnections("10.0.0.1") >= 0, "Active count must not go negative");
    }

    @Test
    void testConcurrentAccess() throws InterruptedException {
        String ip = "10.0.0.1";
        int threadCount = 10;
        int connectionsPerThread = 10;

        Thread[] threads = new Thread[threadCount];
        for (int i = 0; i < threadCount; i++) {
            threads[i] = new Thread(() -> {
                for (int j = 0; j < connectionsPerThread; j++) {
                    store.recordConnection(ip);
                }
            });
            threads[i].start();
        }
        for (Thread t : threads) {
            t.join();
        }

        assertEquals(threadCount * connectionsPerThread, store.getActiveConnections(ip));
    }

    @Test
    void testIpv6Address() {
        String ipv6 = "2001:db8::1";
        store.recordConnection(ipv6);
        store.recordConnection(ipv6);

        assertEquals(2, store.getActiveConnections(ipv6));
    }

    @Test
    void cleanupRacingConnectionsKeepsCountsBalanced() throws InterruptedException {
        // Every idle entry is stale far in the future, so cleanup competes with each connection.
        long future = System.currentTimeMillis() / 1000 + 100_000;
        Thread cleaner = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                store.cleanup(future);
            }
        });
        cleaner.start();
        try {
            for (int i = 0; i < 200_000; i++) {
                store.recordConnection("10.0.0.1");
                store.recordDisconnection("10.0.0.1");
            }
        } finally {
            cleaner.interrupt();
            cleaner.join();
        }

        assertEquals(0, store.getActiveConnections("10.0.0.1"));
        assertEquals(0, store.getNodeActiveConnections());
    }
}
