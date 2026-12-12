package com.mimecast.robin.smtp.security;

import com.mimecast.robin.config.ConfigLoader;
import com.mimecast.robin.config.server.DistributedRateConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.smtp.connection.ConnectionMock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.parallel.Isolated;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Submission limits shared by two nodes through a real Redis.
 * <p>These tests require a Redis instance running on localhost:6379.
 * <p>Tests are only run if REDIS_TEST_ENABLED environment variable is set.
 */
@Isolated
@EnabledIfEnvironmentVariable(named = "REDIS_TEST_ENABLED", matches = "true")
class SharedSubmissionLimitsTest {
    private final DistributedRateConfig config = new DistributedRateConfig(Map.of("enabled", true,
            "host", "localhost", "port", 6379, "keyPrefix", "robin:test:" + UUID.randomUUID() + ":"));
    private final SharedLimitStore storeA = new SharedLimitStore(config);
    private final SharedLimitStore storeB = new SharedLimitStore(config);
    private final SubmissionLimits nodeA = new SubmissionLimits(System::nanoTime, 100, () -> storeA);
    private final SubmissionLimits nodeB = new SubmissionLimits(System::nanoTime, 100, () -> storeB);

    @BeforeEach void init() throws Exception { ConfigLoader.load("src/test/resources/cfg/"); }

    @AfterEach
    void restore() throws Exception {
        storeA.close();
        storeB.close();
        SharedLimitStore.configure(null);
        ConfigLoader.load("src/test/resources/cfg/");
    }

    private void policy(Map<String, Object> account, Map<String, Object> domain) {
        Config.getServer().getMap().put("submissionLimits",
                Map.of("enabled", true, "windowSeconds", 60L, "account", account, "domain", domain));
    }

    @Test
    void accountAndDomainBudgetsAreSharedByNodes() {
        policy(Map.of("messages", 2L), Map.of("messages", 3L));
        assertTrue(nodeA.consume("Alice@Example.com", SubmissionLimits.Resource.MESSAGES, 2));
        assertFalse(nodeB.consume("alice@example.com", SubmissionLimits.Resource.MESSAGES, 1),
                "Node B sees node A's charge");
        assertTrue(nodeB.consume("bob@example.com", SubmissionLimits.Resource.MESSAGES, 1));
        assertFalse(nodeA.consume("carol@example.com", SubmissionLimits.Resource.MESSAGES, 1),
                "The domain budget is shared too");
        assertTrue(nodeA.consume("alice@other.example", SubmissionLimits.Resource.MESSAGES, 1));
    }

    @Test
    void concurrentSessionsAreCountedAcrossNodes() {
        policy(Map.of("concurrentConnections", 1L), Map.of("concurrentConnections", 2L));
        assertTrue(nodeA.admit("alice@example.com", "a1"));
        assertTrue(nodeA.admit("alice@example.com", "a1"), "A session is admitted once");
        assertFalse(nodeB.admit("alice@example.com", "a2"), "Node B sees node A's session");
        assertTrue(nodeB.admit("bob@example.com", "b1"));
        assertFalse(nodeA.admit("carol@example.com", "c1"), "The domain's sessions are shared too");

        nodeA.release("a1");
        assertTrue(nodeB.admit("alice@example.com", "a2"));
    }

    @Test
    void aSessionItsNodeHasNoRoomToTrackLeavesNoSharedSlotTaken() {
        policy(Map.of("concurrentConnections", 1L), Map.of());
        SubmissionLimits full = new SubmissionLimits(System::nanoTime, 2, () -> storeA);
        assertTrue(full.admit("alice@one.example", "a1"), "Its account and domain take the node's room");

        assertThrows(IllegalStateException.class, () -> full.admit("bob@two.example", "b1"));

        assertTrue(nodeB.admit("bob@two.example", "b2"), "The slot of the session that was not admitted is free");
    }

    @Test
    void sessionsAdmittedThroughTheSharedStoreCountOnTheirNodeWhileItCannotBeReached() {
        policy(Map.of("concurrentConnections", 1L), Map.of("concurrentConnections", 2L));
        var unreachable = new SharedLimitStore(new DistributedRateConfig(Map.of("enabled", true,
                "host", "localhost", "port", 1)));
        var store = new java.util.concurrent.atomic.AtomicReference<>(storeA);
        var node = new SubmissionLimits(System::nanoTime, 100, store::get);
        try {
            assertTrue(node.admit("alice@example.com", "a1"));
            assertTrue(node.admit("bob@example.com", "b1"));
            store.set(unreachable);
            assertFalse(node.admit("alice@example.com", "a2"), "The account's session on this node counts");
            assertFalse(node.admit("carol@example.com", "c1"), "The domain's sessions on this node count");
            node.release("a1");
            assertTrue(node.admit("alice@example.com", "a2"));
        } finally {
            unreachable.close();
        }
    }

    @Test
    void failedLoginsOnOneNodeLockTheAccountOnAll() {
        policy(Map.of("authFailures", 2L), Map.of());
        nodeA.recordFailure("alice@example.com");
        assertTrue(nodeB.canAuthenticate("alice@example.com"));
        nodeB.recordFailure("Alice@example.com");
        assertFalse(nodeA.canAuthenticate("alice@example.com"));
        assertFalse(nodeA.admit("alice@example.com", "a1"));
        assertTrue(nodeB.canAuthenticate("bob@example.com"));
    }

    @Test
    void uploadsReserveSharedBytesInBlocksWithoutPassingTheLimit() throws Exception {
        SharedLimitStore.configure(config);
        policy(Map.of("bytes", 100_000L), Map.of());
        String user = "stream-" + UUID.randomUUID() + "@example.com";
        var connection = new ConnectionMock(new StringBuilder());
        connection.getSession().setUsername(user).setAuth(true);
        var received = new ByteArrayOutputStream();
        var stream = SubmissionLimits.receivingStream(connection, received);

        stream.write(new byte[10]);
        assertEquals(64 * 1024, SharedLimitStore.get().count("submission:account:" + user + ":bytes"),
                "A block is reserved");
        stream.write(new byte[1000]);
        assertEquals(64 * 1024, SharedLimitStore.get().count("submission:account:" + user + ":bytes"),
                "Writes within the block need no charge");
        assertFalse(nodeB.consume(user, SubmissionLimits.Resource.BYTES, 40_000), "Node B sees the reservation");

        // The rest of the budget is less than a block, so it is charged exactly.
        stream.write(new byte[64 * 1024 - 1010 + 100_000 - 64 * 1024]);
        assertEquals(100_000, received.size());
        assertThrows(IOException.class, () -> stream.write(1));
        assertEquals(100_000, received.size());
    }

    @Test
    void anUploadGivesBackTheBytesItReservedAndDidNotSend() throws Exception {
        SharedLimitStore.configure(config);
        policy(Map.of("bytes", 1_000_000L), Map.of("bytes", 10_000_000L));
        String user = "stream-" + UUID.randomUUID() + "@example.com";
        var connection = new ConnectionMock(new StringBuilder());
        connection.getSession().setUsername(user).setAuth(true);
        var stream = SubmissionLimits.receivingStream(connection, new ByteArrayOutputStream());

        stream.write(new byte[70_000]);
        stream.write(new byte[10]);
        stream.close();
        stream.close();
        assertEquals(70_010, SharedLimitStore.get().count("submission:account:" + user + ":bytes"));
        assertEquals(70_010, SharedLimitStore.get().count("submission:domain:example.com:bytes"));
    }

    @Test
    void resourcesWithoutALimitAreNotCountedInRedis() {
        policy(Map.of("messages", 5L), Map.of("recipients", 5L));
        assertTrue(nodeA.consume("alice@example.com", SubmissionLimits.Resource.BYTES, 1_000));
        assertTrue(nodeA.consume("alice@example.com", SubmissionLimits.Resource.MESSAGES, 1));
        assertEquals(0, storeA.count("submission:account:alice@example.com:bytes"));
        assertEquals(0, storeA.count("submission:domain:example.com:bytes"));
        assertEquals(1, storeA.count("submission:account:alice@example.com:messages"));
        assertEquals(0, storeA.count("submission:domain:example.com:messages"));
    }
}
