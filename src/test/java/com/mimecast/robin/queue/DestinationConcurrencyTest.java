package com.mimecast.robin.queue;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.mimecast.robin.config.ConfigLoader;
import com.mimecast.robin.config.server.DistributedRateConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.smtp.security.SharedLimitStore;
import com.mimecast.robin.smtp.session.Session;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
class DestinationConcurrencyTest {
    @BeforeEach void init() throws Exception { ConfigLoader.load("src/test/resources/cfg/"); }
    @AfterEach void restore() throws Exception { ConfigLoader.load("src/test/resources/cfg/"); }

    private QueueItem<RelaySession> item(String protocol, String... hosts) {
        return QueueItem.ready(new RelaySession(new Session().setMx(List.of(hosts)).setPort(25)).setProtocol(protocol));
    }

    private RelayDequeue successfulWorker(AtomicInteger calls) {
        return new RelayDequeue(null) {
            @Override public RelayQueueWorkResult processClaimedItem(QueueItem<RelaySession> item, long now) {
                calls.incrementAndGet();
                return new RelayQueueWorkResult(QueueMutation.acknowledge(item), List.of(), List.of());
            }
        };
    }

    private static RelayQueueWorkResult outcome(QueueItem<RelaySession> item, String error) {
        return new RelayQueueWorkResult(error == null ? QueueMutation.acknowledge(item)
                : QueueMutation.reschedule(item, 2000, error), List.of(), List.of());
    }

    /** A worker whose deliveries to dead.example get no reply, and wait for a latch while it is closed. */
    private RelayDequeue scriptedWorker(AtomicInteger calls, List<String> suspended, CountDownLatch hold) {
        return new RelayDequeue(null) {
            @Override public RelayQueueWorkResult processClaimedItem(QueueItem<RelaySession> item, long now) {
                calls.incrementAndGet();
                try {
                    assertTrue(hold.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                boolean dead = item.getPayload().getSession().getMx().contains("dead.example");
                return outcome(item, dead ? "101 Read timed out" : null);
            }

            @Override public RelayQueueWorkResult suspendClaimedItem(QueueItem<RelaySession> item, long now,
                                                                    String reason) {
                suspended.add(reason);
                return outcome(item, reason);
            }
        };
    }

    @Test
    void aDestinationThatDoesNotAnswerHoldsOneWorkerAndOtherAttemptsWaitForTheirRetry() throws Exception {
        // Off by default: health tracking does not depend on a concurrency limit.
        var limits = new DestinationConcurrency(0, 5);
        var calls = new AtomicInteger();
        var suspended = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var open = new CountDownLatch(0);
        try (var executor = Executors.newFixedThreadPool(4)) {
            var completion = new ExecutorCompletionService<RelayQueueWorkResult>(executor);
            assertTrue(RelayQueueService.dispatchClaimedItem(completion, limits,
                    scriptedWorker(calls, suspended, open), item("mx", "dead.example"), 1000, 0).isEmpty());
            assertEquals("101 Read timed out", completion.poll(5, TimeUnit.SECONDS).get().mutation().lastError());
            assertEquals(1, limits.failingDestinations());

            // One delivery tries the failing destination; attempts meanwhile are not tried.
            var held = new CountDownLatch(1);
            var probing = scriptedWorker(calls, suspended, held);
            assertTrue(RelayQueueService.dispatchClaimedItem(completion, limits, probing,
                    item("mx", "dead.example"), 1001, 0).isEmpty());
            for (int i = 0; i < 5; i++) {
                var result = RelayQueueService.dispatchClaimedItem(completion, limits, probing,
                        item("mx", "dead.example"), 1001, 0).orElseThrow();
                assertEquals(QueueMutationType.RESCHEDULE, result.mutation().type());
            }
            assertEquals(5, suspended.size());
            assertEquals("451 4.4.1 Destination not responding: 101 Read timed out", suspended.getFirst());

            // Other destinations are not affected.
            assertTrue(RelayQueueService.dispatchClaimedItem(completion, limits, scriptedWorker(calls, suspended, open),
                    item("mx", "live.example"), 1001, 0).isEmpty());
            assertEquals(QueueMutationType.ACK, completion.poll(5, TimeUnit.SECONDS).get().mutation().type());

            held.countDown();
            assertEquals("101 Read timed out", completion.poll(5, TimeUnit.SECONDS).get().mutation().lastError());
            assertEquals(3, calls.get(), "Only the first delivery, the probe and the other destination were tried");

            // With no delivery trying it, the next attempt tries it again.
            assertTrue(RelayQueueService.dispatchClaimedItem(completion, limits,
                    scriptedWorker(calls, suspended, open), item("mx", "dead.example"), 1002, 0).isEmpty());
            assertNotNull(completion.poll(5, TimeUnit.SECONDS));
            assertEquals(4, calls.get());
            assertEquals(5, suspended.size());
        }
    }

    @Test
    void aDestinationIsFailingOnlyWhileItsDeliveriesGetNoReply() {
        var limits = new DestinationConcurrency(1, 5);
        var dead = item("mx", "dead.example");
        try (var lease = limits.tryAcquire(dead, 1000, 0).orElseThrow()) {
            lease.record(outcome(dead, "421 4.3.2 Service shutting down"), 1000);
        }
        assertEquals(0, limits.failingDestinations(), "A server that replies is not failing");
        try (var lease = limits.tryAcquire(dead, 1000, 0).orElseThrow()) {
            lease.record(outcome(dead, "101 Connection refused"), 1000);
        }
        assertEquals(1, limits.failingDestinations());
        try (var probe = limits.tryAcquire(dead, 1001, 0).orElseThrow()) {
            assertTrue(limits.suspension(dead, 1001, 0).isPresent());
            assertTrue(limits.suspension(item("mx", "other.example"), 1001, 0).isEmpty());
            probe.record(outcome(dead, null), 1001);
        }
        assertEquals(0, limits.failingDestinations(), "A delivery that got a reply clears it");
        try (var lease = limits.tryAcquire(dead, 1002, 0).orElseThrow()) {
            lease.record(outcome(dead, "101 Read timed out"), 1002);
            assertTrue(limits.suspension(dead, 1002, 0).isEmpty(), "Without a delivery trying it, it is tried");
        }
    }

    @Test
    void aConnectionErrorAfterTheServerRepliedDoesNotMarkItFailing() {
        var limits = new DestinationConcurrency(0, 5);
        var busy = item("mx", "busy.example");
        var transactions = busy.getPayload().getSession().getSessionTransactionList();
        transactions.addTransaction("SMTP", "220 busy.example ESMTP", false);
        transactions.addTransaction("SMTP", "101 Connection reset", true);
        try (var lease = limits.tryAcquire(busy, 1000, 0).orElseThrow()) {
            lease.record(outcome(busy, "101 Connection reset"), 1000);
        }
        assertEquals(0, limits.failingDestinations(), "A server that greeted is not failing");

        var dead = item("mx", "dead.example");
        dead.getPayload().getSession().getSessionTransactionList().addTransaction("SMTP", "101 Read timed out", true);
        try (var lease = limits.tryAcquire(dead, 1000, 0).orElseThrow()) {
            lease.record(outcome(dead, "101 Read timed out"), 1000);
        }
        assertEquals(1, limits.failingDestinations(), "A server that never greeted is failing");
    }

    /** An MX item for a domain whose delivery used the given MX host. */
    private QueueItem<RelaySession> hosted(String domain, String mxHost) {
        var item = item("mx", domain);
        item.getPayload().getSession().setFriendRdns(mxHost);
        return item;
    }

    private static void deliver(DestinationConcurrency limits, QueueItem<RelaySession> item, String error, long now) {
        try (var lease = limits.tryAcquire(item, now, 0).orElseThrow()) {
            lease.record(outcome(item, error), now);
        }
    }

    @Test
    void aProviderIsTriedByOneDeliveryOnceTwoOfItsDomainsGetNoReply() {
        var limits = new DestinationConcurrency(0, 5);
        var a = hosted("a.example", "a-example.mail.protection.outlook.com");
        var b = hosted("b.example", "b-example.mail.protection.outlook.com");
        var c = hosted("c.example", "c-example.mail.protection.outlook.com");
        var elsewhere = hosted("d.example", "aspmx.l.google.com");
        deliver(limits, c, null, 1000);
        deliver(limits, elsewhere, null, 1000);

        deliver(limits, a, "101 Connection timed out", 1001);
        assertFalse(limits.isFailing("mx-provider:outlook.com"), "One domain is not enough");
        deliver(limits, b, "101 Connection timed out", 1002);
        assertTrue(limits.isFailing("mx-provider:outlook.com"));

        try (var probe = limits.tryAcquire(a, 1003, 0).orElseThrow()) {
            assertEquals("451 4.4.1 Destination not responding: 101 Connection timed out",
                    limits.suspension(c, 1003, 0).orElseThrow(), "A domain of the provider that never failed waits");
            assertTrue(limits.suspension(elsewhere, 1003, 0).isEmpty(), "Another provider is tried");
            probe.record(outcome(a, null), 1004);
        }
        assertFalse(limits.isFailing("mx-provider:outlook.com"), "Any of its domains replying clears it");
        assertTrue(limits.suspension(c, 1004, 0).isEmpty());
    }

    @Test
    void aSingleDeadServerAtAProviderFailsOnlyItsOwnDomain() {
        var limits = new DestinationConcurrency(0, 5);
        var dead = hosted("dead.example", "mail.dead-example.hosting.example.net");
        var other = hosted("other.example", "mail.other-example.hosting.example.net");
        deliver(limits, other, null, 1000);
        deliver(limits, dead, "101 Connection refused", 1001);
        deliver(limits, dead, "101 Connection refused", 1002);
        assertFalse(limits.isFailing("mx-provider:example.net"));
        try (var probe = limits.tryAcquire(dead, 1003, 0).orElseThrow()) {
            assertTrue(limits.suspension(dead, 1003, 0).isPresent());
            assertTrue(limits.suspension(other, 1003, 0).isEmpty(), "Its other customers are tried");
        }
    }

    @Test
    void domainsThatGetNoReplyAMinuteOrMoreApartDoNotFailTheirProvider() {
        var limits = new DestinationConcurrency(0, 5);
        var first = hosted("first.example", "server1.hosting.example.net");
        var second = hosted("second.example", "server2.hosting.example.net");
        var third = hosted("third.example", "server3.hosting.example.net");
        deliver(limits, first, "101 Connection refused", 1000);
        deliver(limits, second, "101 Connection refused", 1000 + DestinationConcurrency.SILENT_DOMAINS_WINDOW_SECONDS);
        assertFalse(limits.isFailing("mx-provider:example.net"), "Dead servers of unrelated customers");
        deliver(limits, third, "101 Connection refused", 1001 + DestinationConcurrency.SILENT_DOMAINS_WINDOW_SECONDS);
        assertTrue(limits.isFailing("mx-provider:example.net"), "Two within a minute");
    }

    @Test
    void aProviderStaysFailingWhileTheDeliveriesTryingItOneAtATimeGetNoReply() {
        for (var limits : List.of(new DestinationConcurrency(0, 5))) {
            var a = hosted("a.example", "a-example.mail.protection.outlook.com");
            var b = hosted("b.example", "b-example.mail.protection.outlook.com");
            var c = hosted("c.example", "c-example.mail.protection.outlook.com");
            deliver(limits, c, null, 1000);
            deliver(limits, a, "101 Connect timed out", 1001);
            deliver(limits, b, "101 Connect timed out", 1002);

            // Each delivery trying it waits on several dead MX hosts, for over a minute.
            long now = 1002;
            while (now < 1002 + 2 * DestinationConcurrency.FAILING_MEMORY_SECONDS) {
                try (var probe = limits.tryAcquire(a, now, 0).orElseThrow()) {
                    assertTrue(limits.suspension(b, now, 0).isPresent(), "Its other failing domain waits at " + now);
                    assertTrue(limits.suspension(c, now, 0).isPresent(), "Its domain that replied waits at " + now);
                    now += 2 * DestinationConcurrency.SILENT_DOMAINS_WINDOW_SECONDS;
                    probe.record(outcome(a, "101 Connect timed out"), now);
                }
            }
            assertTrue(limits.isFailing("mx-provider:outlook.com"));
        }
    }

    @Test
    void aFailureBeforeReachingAnyServerNeitherFailsNorClearsADestination() {
        var limits = new DestinationConcurrency(0, 5);
        var dead = item("mx", "dead.example");
        deliver(limits, dead, "101 Connection refused", 1000);
        var dns = item("mx", "dead.example");
        dns.getPayload().getSession().getSessionTransactionList()
                .addTransaction("DNS", "451 4.4.3 No reachable MX address", true);
        deliver(limits, dns, "451 4.4.3 No reachable MX address", 1001);
        assertTrue(limits.isFailing("mx-domain:dead.example"));
        var unresolved = item("mx", "new.example");
        unresolved.getPayload().getSession().getSessionTransactionList()
                .addTransaction("DNS", "451 4.4.3 Temporary DNS failure", true);
        deliver(limits, unresolved, "451 4.4.3 Temporary DNS failure", 1001);
        assertFalse(limits.isFailing("mx-domain:new.example"));
    }

    @Test
    void theProviderOfAnMxHostIsItsRegistrableDomain() {
        assertEquals("outlook.com", DestinationConcurrency.provider("contoso-com.mail.protection.outlook.com."));
        assertEquals("google.com", DestinationConcurrency.provider("ASPMX.L.GOOGLE.COM"));
        assertEquals("example.co.uk", DestinationConcurrency.provider("mx1.example.co.uk"));
        assertEquals("mx.provider.test", DestinationConcurrency.provider("mx.provider.test"), "No public suffix");
    }

    @Test
    void anExpiredAttemptIsNeverSuspendedSoItBouncesOnTime() {
        var limits = new DestinationConcurrency(0, 5);
        var dead = item("mx", "dead.example");
        long now = dead.getCreatedAtEpochSeconds() + 60;
        try (var lease = limits.tryAcquire(item("mx", "dead.example"), now, 0).orElseThrow()) {
            lease.record(outcome(dead, "101 Read timed out"), now);
        }
        try (var probe = limits.tryAcquire(item("mx", "dead.example"), now, 0).orElseThrow()) {
            assertTrue(limits.suspension(dead, now, 0).isPresent());
            assertTrue(limits.suspension(dead, now, 60).isEmpty());
        }
    }

    @Test
    void failingDestinationsAreForgottenOnceNoLongerTried() {
        var limits = new DestinationConcurrency(0, 5);
        var first = item("mx", "gone.example");
        try (var lease = limits.tryAcquire(first, 1000, 0).orElseThrow()) {
            lease.record(outcome(first, "101 Connection refused"), 1000);
        }
        long later = 1000 + DestinationConcurrency.FAILING_MEMORY_SECONDS;
        var second = item("mx", "dead.example");
        try (var lease = limits.tryAcquire(second, later, 0).orElseThrow()) {
            lease.record(outcome(second, "101 Connection refused"), later);
            assertEquals(1, limits.failingDestinations(), "The destination mail stopped going to is forgotten");
            assertTrue(limits.suspension(first, later, 0).isEmpty());
        }
    }

    @Test
    void unreachableSharedLimitsFallBackToProcessLocalLeases() {
        var store = new SharedLimitStore(new DistributedRateConfig(Map.of("enabled", true, "host", "localhost",
                "port", 1)));
        try {
            var limits = new DestinationConcurrency(1, 5, store);
            try (var lease = limits.tryAcquire(item("mx", "hot.example"), 1000, 0).orElseThrow()) {
                assertTrue(limits.tryAcquire(item("mx", "hot.example"), 1000, 0).isEmpty(),
                        "The limit still holds while Redis is down");
                assertEquals(1, limits.activeDestinations());
            }
            assertEquals(0, limits.activeDestinations());
        } finally {
            store.close();
        }
    }

    @Test
    void actualProductionPolicyDefersTheThirdHotDestinationButAdmitsAnotherDestination() throws Exception {
        Map<String, Object> policy = new Gson().fromJson(
                Files.readString(Path.of(".suite/cfg-production/queue.json5")),
                new TypeToken<Map<String, Object>>() {}.getType());
        Config.getServer().getMap().put("queue", policy);
        var limits = DestinationConcurrency.fromConfig();
        try (var first = limits.tryAcquire(item("mx", "hot.example"), 1000, 0).orElseThrow();
             var second = limits.tryAcquire(item("mx", "hot.example"), 1000, 0).orElseThrow();
             var other = limits.tryAcquire(item("mx", "other.example"), 1000, 0).orElseThrow()) {
            assertTrue(limits.tryAcquire(item("mx", "hot.example"), 1000, 0).isEmpty());
            assertEquals(1005, limits.defer(item("mx", "hot.example"), 1000, 0, "Busy destination")
                    .nextAttemptAtEpochSeconds());
        }
        assertEquals(0, limits.activeDestinations());
    }

    @Test
    void fallbackEndpointsAreReservedAtomicallyAndReleasedIdempotently() {
        var limits = new DestinationConcurrency(1, 5);
        var first = limits.tryAcquire(item("esmtp", "MX-A.EXAMPLE.", "shared.example"), 1000, 0).orElseThrow();
        assertTrue(limits.tryAcquire(item("lmtp", "mx-b.example", "SHARED.EXAMPLE."), 1000, 0).isEmpty());
        try (var second = limits.tryAcquire(item("esmtp", "mx-b.example"), 1000, 0).orElseThrow()) {
            assertEquals(3, limits.activeDestinations(), "Rejected multi-key admission must not reserve mx-b");
        }
        assertTrue(limits.tryAcquire(item("esmtp", "mx-a.example"), 1000, 0).isEmpty());
        first.close();
        first.close();
        assertEquals(0, limits.activeDestinations());
    }

    @Test
    void concurrentReservationsCannotBothOwnSharedFallbackEndpoint() throws Exception {
        var limits = new DestinationConcurrency(1, 5);
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var a = executor.submit(() -> { start.await(); return limits.tryAcquire(item("esmtp", "a", "shared"), 1000, 0); });
            var b = executor.submit(() -> { start.await(); return limits.tryAcquire(item("esmtp", "b", "shared"), 1000, 0); });
            start.countDown();
            var first = a.get(5, TimeUnit.SECONDS);
            var second = b.get(5, TimeUnit.SECONDS);
            assertNotEquals(first.isPresent(), second.isPresent());
            first.ifPresent(DestinationConcurrency.Lease::close);
            second.ifPresent(DestinationConcurrency.Lease::close);
            assertEquals(0, limits.activeDestinations());
        }
    }

    @Test
    void hotDomainDefersWithoutBlockingOtherDomainWorker() throws Exception {
        var limits = new DestinationConcurrency(1, 5);
        var hot = item("mx", "hot.example");
        var calls = new AtomicInteger();
        try (var executor = Executors.newSingleThreadExecutor();
             var blocked = limits.tryAcquire(hot, 1000, 0).orElseThrow()) {
            var completion = new ExecutorCompletionService<RelayQueueWorkResult>(executor);
            var deferred = RelayQueueService.dispatchClaimedItem(completion, limits, successfulWorker(calls), hot, 1000, 0);
            assertEquals(QueueMutationType.RESCHEDULE, deferred.orElseThrow().mutation().type());
            assertEquals(1005, deferred.orElseThrow().mutation().nextAttemptAtEpochSeconds());
            assertTrue(RelayQueueService.dispatchClaimedItem(completion, limits, successfulWorker(calls),
                    item("mx", "other.example"), 1000, 0).isEmpty());
            var result = completion.poll(5, TimeUnit.SECONDS);
            assertNotNull(result);
            assertEquals(QueueMutationType.ACK, result.get().mutation().type());
            assertEquals(1, calls.get());
            assertEquals(1, limits.activeDestinations());
        }
    }

    @Test
    void saturatedDeferralPreservesDurableAgeAndRetryCountsAndStopsAtExactExpiry() {
        var limits = new DestinationConcurrency(1, 5);
        long now = 1000;
        var relay = RelaySession.restore(new Session().setMx(List.of("hot.example")), "aged", "mx",
                null, null, 3, 100, 900, 900);
        var aged = QueueItem.restore("aged", now - 59, relay);
        var database = new InMemoryQueueDatabase<RelaySession>();
        database.enqueue(aged);
        try (var occupied = limits.tryAcquire(item("mx", "hot.example"), now, 0).orElseThrow()) {
            var claimed = database.claimReady(1, now, "test", now + 100).getFirst();
            assertTrue(limits.tryAcquire(claimed, now, 60).isEmpty());
            var deferred = limits.defer(claimed, now, 60, "Destination concurrency limit");
            assertEquals(now + 1, deferred.nextAttemptAtEpochSeconds());
            database.applyMutations(new QueueMutationBatch<>(List.of(deferred), List.of()));
            var stored = database.getByUID("aged");
            assertEquals(now - 59, stored.getCreatedAtEpochSeconds());
            assertEquals(3, stored.getRetryCount());
            assertEquals(3, stored.getPayload().getRetryCount());
            assertNull(stored.getClaimOwner());
            assertEquals(QueueItemState.READY, stored.getState());
            assertTrue(database.claimReady(1, now, "test", now + 100).isEmpty());
            var expired = database.claimReady(1, now + 1, "test", now + 100).getFirst();
            try (var terminal = limits.tryAcquire(expired, now + 1, 60).orElseThrow()) {
                assertEquals(1, limits.activeDestinations(), "Expired work must not reserve the saturated destination");
                assertThrows(IllegalStateException.class, () -> limits.defer(expired, now + 1, 60, "invalid"));
            }
        }
        database.close();
    }

    @Test
    void submissionRejectionReleasesLeaseAndReturnsDurableDeferral() {
        var limits = new DestinationConcurrency(1, 5);
        var executor = Executors.newSingleThreadExecutor();
        executor.shutdown();
        var calls = new AtomicInteger();
        var result = RelayQueueService.dispatchClaimedItem(new ExecutorCompletionService<>(executor),
                limits, successfulWorker(calls), item("mx", "hot.example"), 1000, 0).orElseThrow();
        assertEquals(QueueMutationType.RESCHEDULE, result.mutation().type());
        assertEquals(0, calls.get());
        assertEquals(0, limits.activeDestinations());
    }

    @Test
    void rejectedAlreadyExpiredWorkProcessesTerminalOutcomeInsteadOfRescheduling() {
        var limits = new DestinationConcurrency(1, 5);
        var executor = Executors.newSingleThreadExecutor();
        executor.shutdown();
        var calls = new AtomicInteger();
        var expired = item("mx", "hot.example");
        long now = expired.getCreatedAtEpochSeconds() + 60;
        try (var occupied = limits.tryAcquire(item("mx", "hot.example"), now, 0).orElseThrow()) {
            var result = RelayQueueService.dispatchClaimedItem(new ExecutorCompletionService<>(executor),
                    limits, successfulWorker(calls), expired, now, 60).orElseThrow();
            assertEquals(QueueMutationType.DEAD, result.mutation().type());
            assertEquals(0, calls.get());
            assertEquals(1, limits.activeDestinations());
        }
    }

    @Test
    void alreadyExpiredDispatchNeverReentersDeliveryEvenIfAgePolicyChanges() throws Exception {
        var limits = new DestinationConcurrency(1, 5);
        var expired = item("mx", "hot.example");
        long now = expired.getCreatedAtEpochSeconds() + 60;
        Config.getServer().getMap().put("queue", Map.of("retry", Map.of("maxAgeSeconds", 0L)));
        var dequeue = new RelayDequeue(null) {
            @Override public RelayQueueWorkResult processClaimedItem(QueueItem<RelaySession> item, long time) {
                throw new AssertionError("Terminal dispatch must not return to delivery or reread expiry policy");
            }
        };
        try (var executor = Executors.newSingleThreadExecutor();
             var occupied = limits.tryAcquire(item("mx", "hot.example"), now, 0).orElseThrow()) {
            var completion = new ExecutorCompletionService<RelayQueueWorkResult>(executor);
            assertTrue(RelayQueueService.dispatchClaimedItem(completion, limits, dequeue, expired, now, 60).isEmpty());
            var result = completion.poll(5, TimeUnit.SECONDS);
            assertNotNull(result);
            assertEquals(QueueMutationType.DEAD, result.get().mutation().type());
            assertEquals(1, limits.activeDestinations());
        }
    }

    @Test
    void workerExceptionAlwaysReleasesLease() throws Exception {
        var limits = new DestinationConcurrency(1, 5);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var completion = new ExecutorCompletionService<RelayQueueWorkResult>(executor);
            var failing = new RelayDequeue(null) {
                @Override public RelayQueueWorkResult processClaimedItem(QueueItem<RelaySession> item, long now) {
                    throw new IllegalStateException("Synthetic worker failure");
                }
            };
            assertTrue(RelayQueueService.dispatchClaimedItem(completion, limits, failing,
                    item("mx", "hot.example"), 1000, 0).isEmpty());
            var result = completion.poll(5, TimeUnit.SECONDS);
            assertNotNull(result);
            assertThrows(java.util.concurrent.ExecutionException.class, result::get);
            assertEquals(0, limits.activeDestinations());
        }
    }

    @Test
    void offPolicyDoesNotInspectOrReserveDestinationsAndMalformedLimitsAreRejected() {
        var limits = new DestinationConcurrency(0, 5);
        var noDestination = item("mx", "hot");
        noDestination.getPayload().getSession().setMx(null);
        try (var a = limits.tryAcquire(noDestination, 1000, 0).orElseThrow();
             var b = limits.tryAcquire(item("mx", "hot"), 1000, 0).orElseThrow()) {
            assertEquals(0, limits.activeDestinations());
        }
        assertThrows(IllegalArgumentException.class, () -> new DestinationConcurrency(-1, 5));
        assertThrows(IllegalArgumentException.class, () -> new DestinationConcurrency(1, 0));
        Config.getServer().getMap().put("queue", Map.of("maxConcurrentPerDestination", 0.5));
        assertThrows(IllegalArgumentException.class, DestinationConcurrency::fromConfig);
    }

    @Test
    void unresolvedLegacyMetadataIsGroupedWithoutBlockingExistingDeliveryValidation() {
        var limits = new DestinationConcurrency(1, 5);
        var absent = item("mx", "hot");
        absent.getPayload().getSession().setMx(null);
        var invalid = item("mx", "hot");
        invalid.getPayload().getSession().setMx(java.util.Collections.singletonList(null));
        try (var admitted = limits.tryAcquire(absent, 1000, 0).orElseThrow()) {
            assertTrue(limits.tryAcquire(invalid, 1000, 0).isEmpty());
            assertEquals(1, limits.activeDestinations());
        }
        assertEquals(0, limits.activeDestinations());
    }
}
