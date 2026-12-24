package com.mimecast.robin.smtp.security;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.mimecast.robin.config.ConfigLoader;
import com.mimecast.robin.config.server.DistributedRateConfig;
import com.mimecast.robin.config.server.RspamdConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.sasl.RecipientDirectory;
import com.mimecast.robin.smtp.connection.ConnectionMock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
class SubmissionLimitsTest {
    private final AtomicLong time = new AtomicLong();
    private final SubmissionLimits limits = new SubmissionLimits(time::get, 100);

    @BeforeEach void init() throws Exception { ConfigLoader.load("src/test/resources/cfg/"); }
    @AfterEach void restore() throws Exception { ConfigLoader.load("src/test/resources/cfg/"); }

    private void policy(Map<String, Object> account, Map<String, Object> domain) {
        Config.getServer().getMap().put("submissionLimits",
                Map.of("enabled", true, "windowSeconds", 60L, "account", account, "domain", domain));
    }

    @Test
    void unreachableSharedLimitsFallBackToProcessLocalBudgets() {
        var store = new SharedLimitStore(new DistributedRateConfig(Map.of("enabled", true, "host", "localhost",
                "port", 1)));
        try {
            var fallback = new SubmissionLimits(time::get, 100, () -> store);
            policy(Map.of("messages", 1L, "concurrentConnections", 1L, "authFailures", 1L), Map.of());
            assertTrue(fallback.consume("alice@example.com", SubmissionLimits.Resource.MESSAGES, 1));
            assertFalse(fallback.consume("alice@example.com", SubmissionLimits.Resource.MESSAGES, 1),
                    "The limit still holds while Redis is down");
            assertTrue(fallback.admit("alice@example.com", "a1"));
            assertFalse(fallback.admit("alice@example.com", "a2"));
            fallback.release("a1");
            assertTrue(fallback.admit("alice@example.com", "a2"));
            fallback.recordFailure("bob@example.com");
            assertFalse(fallback.canAuthenticate("bob@example.com"));
        } finally {
            store.close();
        }
    }

    @Test
    void productionTemplatesEnablePoliciesAndEnforceTheActualAccountBudget() throws Exception {
        Map<String, Object> production = new Gson().fromJson(
                Files.readString(Path.of(".suite/cfg-production/server.json5")),
                new TypeToken<Map<String, Object>>() {}.getType());
        Config.getServer().getMap().putAll(production);
        assertTrue(SenderAuthorization.isEnabled());
        assertTrue(RecipientDirectory.isEnabled());
        Map<String, Object> scanner = new Gson().fromJson(
                Files.readString(Path.of(".suite/cfg-production/rspamd.json5")),
                new TypeToken<Map<String, Object>>() {}.getType());
        assertTrue(new RspamdConfig(scanner).isDkimSigningRequired());
        assertTrue(limits.consume("alice@example.test", SubmissionLimits.Resource.MESSAGES, 200));
        assertFalse(limits.consume("alice@example.test", SubmissionLimits.Resource.MESSAGES, 1));
        assertTrue(limits.consume("bob@example.test", SubmissionLimits.Resource.MESSAGES, 1));
    }

    @Test
    void accountAndDomainBudgetsAreIndependentOfSharedPeerIpAndChargesAreAtomic() {
        policy(Map.of("messages", 2L), Map.of("messages", 3L));
        assertTrue(limits.consume("Alice@Example.com", SubmissionLimits.Resource.MESSAGES, 2));
        assertFalse(limits.consume("alice@example.com", SubmissionLimits.Resource.MESSAGES, 1));
        assertTrue(limits.consume("bob@example.com", SubmissionLimits.Resource.MESSAGES, 1));
        assertFalse(limits.consume("bob@example.com", SubmissionLimits.Resource.MESSAGES, 1));
        assertTrue(limits.consume("alice@other.example", SubmissionLimits.Resource.MESSAGES, 1));
    }

    @Test
    void recipientAndByteLimitsIncludeExactBoundaryAndRejectedChargesConsumeNeitherBudget() {
        policy(Map.of("bytes", 8L, "recipients", 3L), Map.of("bytes", 12L));
        assertTrue(limits.consume("alice@example.com", SubmissionLimits.Resource.BYTES, 8));
        assertFalse(limits.consume("alice@example.com", SubmissionLimits.Resource.BYTES, 1));
        assertTrue(limits.consume("bob@example.com", SubmissionLimits.Resource.BYTES, 4));
        assertFalse(limits.consume("bob@example.com", SubmissionLimits.Resource.BYTES, 1));
        policy(Map.of("bytes", 8L, "recipients", 3L), Map.of());
        assertTrue(limits.consume("bob@example.com", SubmissionLimits.Resource.BYTES, 4));
        assertTrue(limits.consume("alice@example.com", SubmissionLimits.Resource.RECIPIENTS, 3));
        assertFalse(limits.consume("alice@example.com", SubmissionLimits.Resource.RECIPIENTS, 1));
    }

    @Test
    void concurrentSessionsAreReleasedAndWindowResetDoesNotForgetActiveSessions() {
        policy(Map.of("concurrentConnections", 1L), Map.of("concurrentConnections", 2L));
        assertTrue(limits.admit("alice@example.com", "a1"));
        assertTrue(limits.admit("alice@example.com", "a1"));
        assertFalse(limits.admit("alice@example.com", "a2"));
        assertTrue(limits.admit("bob@example.com", "b1"));
        assertFalse(limits.admit("carol@example.com", "c1"));
        time.set(TimeUnit.SECONDS.toNanos(60));
        assertFalse(limits.admit("alice@example.com", "a2"));
        limits.release("a1");
        assertTrue(limits.admit("carol@example.com", "c1"));
        limits.release("a1");
        assertFalse(limits.admit("carol@example.com", "c2"));
    }

    @Test
    void authFailureThrottleOnlyLocksTheNamedAccountAndRecoversAtWindowBoundary() {
        policy(Map.of("authFailures", 2L), Map.of());
        limits.recordFailure("alice@example.com");
        assertTrue(limits.canAuthenticate("alice@example.com"));
        limits.recordFailure("ALICE@EXAMPLE.COM");
        assertFalse(limits.canAuthenticate("alice@example.com"));
        assertFalse(limits.admit("alice@example.com", "a1"));
        assertTrue(limits.canAuthenticate("bob@example.com"));
        time.set(TimeUnit.SECONDS.toNanos(60));
        assertTrue(limits.canAuthenticate("alice@example.com"));
    }

    @Test
    void concurrentDomainChargesCannotRacePastTheLimit() throws Exception {
        policy(Map.of(), Map.of("messages", 1L));
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var a = executor.submit(() -> { start.await(); return limits.consume("alice@example.com", SubmissionLimits.Resource.MESSAGES, 1); });
            var b = executor.submit(() -> { start.await(); return limits.consume("bob@example.com", SubmissionLimits.Resource.MESSAGES, 1); });
            start.countDown();
            assertNotEquals(a.get(5, TimeUnit.SECONDS), b.get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void boundedTrackingFailsExplicitlyAndReclaimsExpiredInactiveKeys() {
        policy(Map.of("messages", 1L), Map.of());
        var bounded = new SubmissionLimits(time::get, 2);
        assertTrue(bounded.consume("alice@example.com", SubmissionLimits.Resource.MESSAGES, 1));
        assertThrows(IllegalStateException.class,
                () -> bounded.consume("bob@example.com", SubmissionLimits.Resource.MESSAGES, 1));
        time.set(TimeUnit.SECONDS.toNanos(60));
        assertTrue(bounded.consume("bob@example.com", SubmissionLimits.Resource.MESSAGES, 1));
    }

    @Test
    void unknownAuthNamesCannotExhaustVerifiedSubmissionTracker() {
        policy(Map.of("authFailures", 2L, "concurrentConnections", 1L), Map.of());
        var bounded = new SubmissionLimits(time::get, 2);
        bounded.recordFailure("unknown1@example.com");
        bounded.recordFailure("unknown2@example.com");
        assertThrows(IllegalStateException.class, () -> bounded.recordFailure("unknown3@example.com"));
        assertTrue(bounded.canAuthenticate("verified@example.com"));
        assertTrue(bounded.admit("verified@example.com", "verified-session"));
    }

    @Test
    void madeUpLoginNamesCannotFillTheSharedStore() {
        policy(Map.of("authFailures", 2L), Map.of());
        try (var store = new CountingStore()) {
            var bounded = new SubmissionLimits(time::get, 2, () -> store);
            bounded.recordFailure("alice@example.com");
            bounded.recordFailure("unknown1@example.com");
            bounded.recordFailure("unknown2@example.com");
            assertEquals(Map.of("submission:failures:alice@example.com", 1L,
                    "submission:failures:unknown1@example.com", 1L), store.counters, "Two names a window");
            assertTrue(bounded.canAuthenticate("unknown2@example.com"));

            bounded.recordFailure("alice@example.com");
            assertFalse(bounded.canAuthenticate("alice@example.com"), "A name counted in Redis stays counted there");
            assertEquals(2L, store.counters.get("submission:failures:alice@example.com"));
            bounded.recordFailure("unknown2@example.com");
            assertFalse(bounded.canAuthenticate("unknown2@example.com"), "Further names are counted on the node");
            assertFalse(bounded.admit("unknown2@example.com", "u2"));

            time.set(TimeUnit.SECONDS.toNanos(60));
            store.counters.clear();
            bounded.recordFailure("unknown3@example.com");
            assertEquals(Map.of("submission:failures:unknown3@example.com", 1L), store.counters,
                    "The next window counts new names in Redis again");
        }
    }

    @Test
    void sessionsAdmittedWhileSharedLimitsWereUnavailableCountAgainstTheSharedLimitUntilTheyEnd() {
        policy(Map.of("concurrentConnections", 2L), Map.of("concurrentConnections", 5L));
        try (var store = new CountingStore()) {
            var recovered = new SubmissionLimits(time::get, 100, () -> store);
            store.unavailable = true;
            assertTrue(recovered.admit("alice@example.com", "a1"));
            assertTrue(recovered.admit("alice@example.com", "a2"));

            store.unavailable = false;
            assertFalse(recovered.admit("alice@example.com", "a3"), "Both slots are taken, on this node");
            recovered.release("a1");
            assertTrue(recovered.admit("alice@example.com", "a3"));
            assertEquals(Map.of("submission:account:alice@example.com", 1, "submission:domain:example.com", 4),
                    store.maxima, "Asked for what the session still open here leaves");
        }
    }

    @Test
    void failuresCountedWhileSharedLimitsWereUnavailableAddToThoseCountedSince() {
        policy(Map.of("authFailures", 2L), Map.of());
        try (var store = new CountingStore()) {
            var recovered = new SubmissionLimits(time::get, 100, () -> store);
            store.unavailable = true;
            recovered.recordFailure("alice@example.com");
            store.unavailable = false;
            assertTrue(recovered.canAuthenticate("alice@example.com"));

            recovered.recordFailure("alice@example.com");

            assertFalse(recovered.canAuthenticate("alice@example.com"), "One counted here and one in Redis");
        }
    }

    /**
     * A shared store holding window counters and slots in memory, which can be made unavailable.
     */
    private static final class CountingStore extends SharedLimitStore {
        final Map<String, Long> counters = new java.util.concurrent.ConcurrentHashMap<>();
        private final Map<String, Map<String, Integer>> leases = new java.util.concurrent.ConcurrentHashMap<>();
        volatile Map<String, Integer> maxima = Map.of();
        volatile boolean unavailable;

        CountingStore() {
            super(new DistributedRateConfig(Map.of("enabled", true, "host", "localhost", "port", 1)));
        }

        @Override public boolean charge(List<Charge> charges, long windowSeconds) {
            reach();
            charges.forEach(charge -> counters.merge(charge.name(), charge.amount(), Long::sum));
            return true;
        }

        @Override public long count(String name) {
            reach();
            return counters.getOrDefault(name, 0L);
        }

        @Override public String acquire(Map<String, Integer> maxima) {
            reach();
            this.maxima = Map.copyOf(maxima);
            for (var slot : maxima.entrySet()) {
                if (leases.values().stream().filter(lease -> lease.containsKey(slot.getKey())).count() >= slot.getValue()) {
                    return null;
                }
            }
            String leaseId = java.util.UUID.randomUUID().toString();
            leases.put(leaseId, Map.copyOf(maxima));
            return leaseId;
        }

        @Override public void release(String leaseId) {
            leases.remove(leaseId);
        }

        private void reach() {
            if (unavailable) {
                throw new DistributedRedis.Unavailable("test", "unavailable", null);
            }
        }
    }

    @Test
    void sessionTrackingIsBoundedEvenWhenConcurrentConnectionQuotasAreUnlimited() {
        policy(Map.of(), Map.of());
        var bounded = new SubmissionLimits(time::get, 2);
        assertTrue(bounded.admit("alice@example.com", "a1"));
        assertTrue(bounded.admit("alice@example.com", "a2"));
        assertThrows(IllegalStateException.class, () -> bounded.admit("alice@example.com", "a3"));
        bounded.release("a1");
        assertTrue(bounded.admit("alice@example.com", "a3"));
        assertThrows(IllegalArgumentException.class, () -> bounded.admit("alice@example.com", ""));
    }

    @Test
    void invalidPolicyIsNotUnlimitedAndDisabledDefaultsPreserveLegacyBehavior() {
        assertTrue(limits.consume("alice@example.com", SubmissionLimits.Resource.BYTES, Long.MAX_VALUE));
        policy(Map.of("messages", -1L), Map.of());
        assertThrows(IllegalArgumentException.class,
                () -> limits.consume("alice@example.com", SubmissionLimits.Resource.MESSAGES, 1));
    }

    @Test
    void malformedFractionalOrUnknownSettingsCannotSilentlyDisableLimits() {
        for (var account : List.<Map<String, Object>>of(Map.of("bytes", 0.5), Map.of("bytes", "invalid"),
                Map.of("bytez", 1L), Map.of("bytes", "9223372036854775808"))) {
            policy(account, Map.of());
            assertThrows(IllegalArgumentException.class, () -> limits.canAuthenticate("alice@example.com"));
        }
        Config.getServer().getMap().put("submissionLimits", Map.of("enabled", "true"));
        assertThrows(IllegalArgumentException.class, () -> limits.canAuthenticate("alice@example.com"));
        Config.getServer().getMap().put("submissionLimits", Map.of("account", "invalid"));
        assertThrows(IllegalArgumentException.class, () -> limits.canAuthenticate("alice@example.com"));
    }

    @Test
    void uploadStreamChecksBytesBeforeWritingAndDoesNotDoubleChargeBulkWrites() throws Exception {
        policy(Map.of("bytes", 5L), Map.of());
        var connection = new ConnectionMock(new StringBuilder());
        connection.getSession().setUsername("stream-" + java.util.UUID.randomUUID() + "@example.com").setAuth(true);
        var received = new ByteArrayOutputStream();
        var stream = SubmissionLimits.receivingStream(connection, received);
        stream.write(new byte[]{1, 2, 3, 4, 5});
        assertThrows(IOException.class, () -> stream.write(6));
        assertEquals(5, received.size());
        stream.close();
    }

    @Test
    void uploadStreamKeepsTheByteLimitWhileSharedLimitsAreUnreachable() throws Exception {
        SharedLimitStore.configure(new DistributedRateConfig(Map.of("enabled", true, "host", "localhost",
                "port", 1)));
        try {
            policy(Map.of("bytes", 100_000L), Map.of());
            var connection = new ConnectionMock(new StringBuilder());
            connection.getSession().setUsername("stream-" + java.util.UUID.randomUUID() + "@example.com").setAuth(true);
            var received = new ByteArrayOutputStream();
            var stream = SubmissionLimits.receivingStream(connection, received);
            stream.write(new byte[10]);
            stream.write(new byte[99_990]);
            assertThrows(IOException.class, () -> stream.write(1));
            assertEquals(100_000, received.size());
            stream.close();
        } finally {
            SharedLimitStore.configure(null);
        }
    }

    @Test
    void aLargeUploadWaitsForAHungRedisOnceNotOnEveryWrite() throws Exception {
        // Accepts connections and never answers, as a hung Redis does.
        try (var hung = new java.net.ServerSocket(0)) {
            SharedLimitStore.configure(new DistributedRateConfig(Map.of("enabled", true, "host", "127.0.0.1",
                    "port", hung.getLocalPort(), "timeoutMillis", 200, "retrySeconds", 60)));
            try {
                policy(Map.of("bytes", 20_000_000L), Map.of());
                var connection = new ConnectionMock(new StringBuilder());
                connection.getSession().setUsername("stream-" + java.util.UUID.randomUUID() + "@example.com").setAuth(true);
                var received = new ByteArrayOutputStream();
                long started = System.nanoTime();
                try (var stream = SubmissionLimits.receivingStream(connection, received)) {
                    // 10 MB in 8 KB writes, each needing more than the shared block reserved.
                    byte[] chunk = new byte[8 * 1024];
                    for (int i = 0; i < 1280; i++) {
                        stream.write(chunk);
                    }
                }
                long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                assertEquals(1280 * 8 * 1024, received.size());
                assertTrue(elapsed < 5000, "A few timeouts of 200 ms at most, not one per write: " + elapsed);
            } finally {
                SharedLimitStore.configure(null);
            }
        }
    }

    @Test
    void messagesWhileSharedLimitsAreUnreachableAreChargedWhatTheyUse() throws Exception {
        SharedLimitStore.configure(new DistributedRateConfig(Map.of("enabled", true, "host", "localhost",
                "port", 1)));
        try {
            policy(Map.of("bytes", 100_000L), Map.of());
            String username = "stream-" + java.util.UUID.randomUUID() + "@example.com";
            for (int message = 0; message < 2; message++) {
                var connection = new ConnectionMock(new StringBuilder());
                connection.getSession().setUsername(username).setAuth(true);
                var received = new ByteArrayOutputStream();
                try (var stream = SubmissionLimits.receivingStream(connection, received)) {
                    stream.write(new byte[40_000]);
                }
                assertEquals(40_000, received.size(), "Two messages fit in the hour's budget");
            }
        } finally {
            SharedLimitStore.configure(null);
        }
    }
}
