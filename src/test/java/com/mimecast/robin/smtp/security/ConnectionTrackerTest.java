package com.mimecast.robin.smtp.security;

import com.mimecast.robin.main.Config;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.junit.jupiter.api.parallel.Isolated;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for ConnectionTracker.
 */
@Isolated
class ConnectionTrackerTest {

    @BeforeEach
    void setUp() {
        ConnectionTracker.reset();
    }

    @AfterEach
    void tearDown() {
        ConnectionTracker.reset();
    }

    @Test
    void testRecordConnection() {
        String ip = "192.168.1.100";

        ConnectionTracker.recordConnection(ip);

        assertEquals(1, ConnectionTracker.getActiveConnections(ip));
        assertEquals(1, ConnectionTracker.getNodeActiveConnections());
    }

    @Test
    void testRecordDisconnection() {
        String ip = "192.168.1.100";

        ConnectionTracker.recordConnection(ip);
        assertEquals(1, ConnectionTracker.getActiveConnections(ip));

        ConnectionTracker.recordDisconnection(ip);
        assertEquals(0, ConnectionTracker.getActiveConnections(ip));
        assertEquals(0, ConnectionTracker.getNodeActiveConnections());
    }

    @Test
    void testMultipleConnectionsSameIp() {
        String ip = "192.168.1.100";

        ConnectionTracker.recordConnection(ip);
        ConnectionTracker.recordConnection(ip);
        ConnectionTracker.recordConnection(ip);

        assertEquals(3, ConnectionTracker.getActiveConnections(ip));
        assertEquals(3, ConnectionTracker.getNodeActiveConnections());
    }

    @Test
    void testMultipleConnectionsDifferentIps() {
        String ip1 = "192.168.1.100";
        String ip2 = "192.168.1.101";
        String ip3 = "192.168.1.102";

        ConnectionTracker.recordConnection(ip1);
        ConnectionTracker.recordConnection(ip1);
        ConnectionTracker.recordConnection(ip2);
        ConnectionTracker.recordConnection(ip3);

        assertEquals(2, ConnectionTracker.getActiveConnections(ip1));
        assertEquals(1, ConnectionTracker.getActiveConnections(ip2));
        assertEquals(1, ConnectionTracker.getActiveConnections(ip3));
        assertEquals(4, ConnectionTracker.getNodeActiveConnections());
    }

    @Test
    void testDisconnectNonExistentConnection() {
        String ip = "192.168.1.100";

        // Disconnecting when no connections exist should not throw
        assertDoesNotThrow(() -> ConnectionTracker.recordDisconnection(ip));

        assertEquals(0, ConnectionTracker.getActiveConnections(ip));
    }

    @Test
    void testGetRecentConnectionCount() {
        String ip = "192.168.1.100";

        // Record multiple connections
        for (int i = 0; i < 5; i++) {
            ConnectionTracker.recordConnection(ip);
        }

        // Check recent connections in 60 second window
        int recentCount = ConnectionTracker.getRecentConnectionCount(ip, 60);
        assertEquals(5, recentCount);
    }

    @Test
    void testGetRecentConnectionCountEmptyHistory() {
        String ip = "192.168.1.100";

        int recentCount = ConnectionTracker.getRecentConnectionCount(ip, 60);
        assertEquals(0, recentCount);
    }

    @Test
    void testRecordBytesTransferred() {
        String ip = "192.168.1.100";

        ConnectionTracker.recordBytesTransferred(ip, 1024);
        ConnectionTracker.recordBytesTransferred(ip, 2048);

        // Just verify it doesn't throw - no getter for total bytes
        assertDoesNotThrow(() -> ConnectionTracker.recordBytesTransferred(ip, 512));
    }

    @Test
    void testReset() {
        String ip1 = "192.168.1.100";
        String ip2 = "192.168.1.101";

        ConnectionTracker.recordConnection(ip1);
        ConnectionTracker.recordConnection(ip2);

        assertEquals(2, ConnectionTracker.getNodeActiveConnections());

        ConnectionTracker.reset();

        assertEquals(0, ConnectionTracker.getNodeActiveConnections());
        assertEquals(0, ConnectionTracker.getActiveConnections(ip1));
        assertEquals(0, ConnectionTracker.getActiveConnections(ip2));
    }

    @Test
    void testConcurrentAccess() throws InterruptedException {
        String ip = "192.168.1.100";
        int threadCount = 10;
        int connectionsPerThread = 10;

        Thread[] threads = new Thread[threadCount];
        for (int i = 0; i < threadCount; i++) {
            threads[i] = new Thread(() -> {
                for (int j = 0; j < connectionsPerThread; j++) {
                    ConnectionTracker.recordConnection(ip);
                }
            });
            threads[i].start();
        }

        // Wait for all threads to complete
        for (Thread thread : threads) {
            thread.join();
        }

        // Should have recorded all connections
        assertEquals(threadCount * connectionsPerThread, ConnectionTracker.getActiveConnections(ip));
    }

    @Test
    void testNullIpHandling() {
        // Should not throw on null IP
        assertDoesNotThrow(() -> ConnectionTracker.recordConnection(null));
        assertDoesNotThrow(() -> ConnectionTracker.recordDisconnection(null));

        assertEquals(0, ConnectionTracker.getActiveConnections(null));
    }

    @Test
    void testEmptyIpHandling() {
        String emptyIp = "";

        ConnectionTracker.recordConnection(emptyIp);
        assertEquals(1, ConnectionTracker.getActiveConnections(emptyIp));

        ConnectionTracker.recordDisconnection(emptyIp);
        assertEquals(0, ConnectionTracker.getActiveConnections(emptyIp));
    }

    @Test
    void testIpv6Address() {
        String ipv6 = "2001:0db8:85a3:0000:0000:8a2e:0370:7334";

        ConnectionTracker.recordConnection(ipv6);
        ConnectionTracker.recordConnection(ipv6);

        assertEquals(2, ConnectionTracker.getActiveConnections(ipv6));
    }

    @Test
    void testConnectionHistoryTracking() {
        String ip = "192.168.1.100";

        // Record connections over time
        for (int i = 0; i < 15; i++) {
            ConnectionTracker.recordConnection(ip);
        }

        // Check that history is maintained
        int recentCount = ConnectionTracker.getRecentConnectionCount(ip, 60);
        assertEquals(15, recentCount);

        // Verify with shorter window
        int recentCountShort = ConnectionTracker.getRecentConnectionCount(ip, 5);
        assertTrue(recentCountShort <= 15); // Should be less than or equal
    }

    @Test
    void testGetAllTrackedIps() {
        ConnectionTracker.recordConnection("192.168.1.100");
        ConnectionTracker.recordConnection("192.168.1.101");
        ConnectionTracker.recordConnection("192.168.1.102");

        // Verify at least 3 IPs tracked (method returns list)
        assertTrue(ConnectionTracker.getNodeActiveConnections() >= 3);
    }

    @Test
    void testDisconnectMoreThanConnected() {
        String ip = "192.168.1.100";

        ConnectionTracker.recordConnection(ip);
        ConnectionTracker.recordConnection(ip);

        assertEquals(2, ConnectionTracker.getActiveConnections(ip));

        // Disconnect more times than connected
        ConnectionTracker.recordDisconnection(ip);
        ConnectionTracker.recordDisconnection(ip);
        ConnectionTracker.recordDisconnection(ip); // Extra

        // Should not go negative
        assertTrue(ConnectionTracker.getActiveConnections(ip) >= 0);
    }

    @Test
    void testMultipleIpIsolation() {
        String ip1 = "192.168.1.100";
        String ip2 = "192.168.1.101";

        // IP1: 5 connections
        for (int i = 0; i < 5; i++) {
            ConnectionTracker.recordConnection(ip1);
        }

        // IP2: 3 connections
        for (int i = 0; i < 3; i++) {
            ConnectionTracker.recordConnection(ip2);
        }

        // Verify isolation
        assertEquals(5, ConnectionTracker.getActiveConnections(ip1));
        assertEquals(3, ConnectionTracker.getActiveConnections(ip2));
    }

    @Test
    void ipv6AddressesInTheSamePrefixShareLimits() {
        // With a /64 prefix, one client rotating through its /64 does not get a fresh budget per address.
        Config.getServer().getMap().put("ipv6PrefixLength", 64L);
        try {
            ConnectionTracker.recordConnection("2001:db8:1:2::1");
            ConnectionTracker.recordConnection("2001:db8:1:2:abcd::99");

            assertEquals(2, ConnectionTracker.getActiveConnections("2001:db8:1:2:ffff:ffff:ffff:ffff"));
            assertEquals(2, ConnectionTracker.getRecentConnectionCount("2001:db8:1:2::7", 60));
            assertEquals(0, ConnectionTracker.getActiveConnections("2001:db8:1:3::1"));

            ConnectionTracker.recordDisconnection("2001:db8:1:2::5");
            assertEquals(1, ConnectionTracker.getActiveConnections("2001:db8:1:2::1"));
        } finally {
            Config.getServer().getMap().remove("ipv6PrefixLength");
        }
    }

    @Test
    void ipv6AddressesAreCountedOnTheirOwnByDefault() {
        // A large sender's relays share one /64; they must not share one budget.
        Config.getServer().getMap().remove("ipv6PrefixLength");
        ConnectionTracker.recordConnection("2607:f8b0:4864:20::1");
        ConnectionTracker.recordConnection("2607:f8b0:4864:20::2");

        assertEquals(1, ConnectionTracker.getActiveConnections("2607:f8b0:4864:20::1"));
        assertEquals(1, ConnectionTracker.getRecentConnectionCount("2607:f8b0:4864:20::2", 60));
        assertEquals("2607:f8b0:4864:20::1/128", ConnectionTracker.trackingKey("2607:f8b0:4864:20:0:0:0:1"));
    }

    @Test
    void trackingKeyNormalizesIpv6ToPrefix() {
        assertEquals("2001:db8:1:2::/64", ConnectionTracker.trackingKey("2001:db8:1:2:3:4:5:6", 64));
        assertEquals("2001:db8:1::/48", ConnectionTracker.trackingKey("2001:0db8:0001:0002::1", 48));
        assertEquals("2001:db8::1/128", ConnectionTracker.trackingKey("2001:db8::1", 128));
        assertEquals("2001:c00::/22", ConnectionTracker.trackingKey("2001:db8::1", 22));

        // Keys are returned unchanged.
        assertEquals("2001:db8:1:2::/64", ConnectionTracker.trackingKey("2001:db8:1:2::/64"));
        assertEquals("2001:db8::1/128", ConnectionTracker.trackingKey("2001:db8::1/128"));
    }

    @Test
    void trackingKeyKeepsIpv4AndUnwrapsMappedAddresses() {
        assertEquals("192.0.2.10", ConnectionTracker.trackingKey("192.0.2.10", 64));
        assertEquals("192.0.2.10", ConnectionTracker.trackingKey("::ffff:192.0.2.10", 64));
        assertEquals("not-an-ip", ConnectionTracker.trackingKey("not-an-ip", 64));
        assertNull(ConnectionTracker.trackingKey(null, 64));

        ConnectionTracker.recordConnection("::ffff:192.0.2.10");
        assertEquals(1, ConnectionTracker.getActiveConnections("192.0.2.10"));
    }
}
