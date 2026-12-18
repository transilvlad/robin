package com.mimecast.robin.queue;

import com.mimecast.robin.config.ConfigLoader;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Factories;
import com.mimecast.robin.metrics.MetricsRegistry;
import com.mimecast.robin.smtp.session.Session;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Claim renewal by the dispatcher: a delivery keeps its claim while it runs and until its outcome is
 * committed, and only while it still holds that claim. A node that stops hands back the claims of
 * deliveries still running.
 */
@Isolated
class RelayClaimRenewalTest {
    private static final String OWNER = "robin-renewal-test";

    private PersistentQueue<RelaySession> queue;
    private final DestinationConcurrency limits = new DestinationConcurrency(10, 5);
    private final long now = Instant.now().getEpochSecond();
    private final PrometheusMeterRegistry metrics = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);

    @BeforeEach
    void setUp() throws Exception {
        ConfigLoader.load("src/test/resources/cfg/");
        queue = PersistentQueue.getInstance();
        queue.clear();
        MetricsRegistry.register(metrics, null);
    }

    @AfterEach
    void tearDown() {
        queue.clear();
        MetricsRegistry.register(null, null);
    }

    @Test
    void aDeliveryNearItsClaimExpiryIsRenewedUntilItsWorkerReturns() throws Exception {
        QueueItem<RelaySession> item = claimed("long", now + 10);
        CountDownLatch finish = new CountDownLatch(1);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var completion = new ExecutorCompletionService<RelayQueueWorkResult>(executor);
            try {
                assertTrue(RelayQueueService.dispatchClaimedItem(completion, limits, blockingWorker(finish),
                        item, now, 0).isEmpty());

                RelayQueueService.renewClaims(queue, List.of(), now);
                long renewed = item.getHeldClaimUntilEpochSeconds();
                assertTrue(renewed > now + 10, "The claim is extended once less than half the timeout is left");
                assertEquals(renewed, queue.getByUID(item.getUid()).getClaimedUntilEpochSeconds());

                RelayQueueService.renewClaims(queue, List.of(), now);
                assertEquals(renewed, item.getHeldClaimUntilEpochSeconds(), "A claim with time left is not extended");
            } finally {
                finish.countDown();
            }

            var result = completion.poll(5, TimeUnit.SECONDS);
            assertNotNull(result);
            QueueMutation<RelaySession> outcome = result.get().mutation();
            long held = item.getHeldClaimUntilEpochSeconds();
            RelayQueueService.renewClaims(queue, List.of(), held);
            assertEquals(held, queue.getByUID(item.getUid()).getClaimedUntilEpochSeconds(),
                    "A delivery whose worker returned is no longer renewed as a delivery");

            // Until its outcome is committed, for example while commits fail, the outcome keeps the claim.
            RelayQueueService.renewClaims(queue, List.of(outcome), held);
            long waiting = item.getHeldClaimUntilEpochSeconds();
            assertTrue(waiting > held, "An outcome waiting to be committed is renewed");
            assertEquals(waiting, queue.getByUID(item.getUid()).getClaimedUntilEpochSeconds());

            assertEquals(Set.of(), queue.applyMutations(new QueueMutationBatch<>(List.of(outcome), List.of())),
                    "The outcome is committed under the renewed claim");
            assertEquals(QueueItemState.READY, queue.getByUID(item.getUid()).getState());
            assertNull(metrics.find("robin.queue.claim.lost").counter(), "No claim is lost");
        }
    }

    @Test
    void anOutcomeWaitingPastTheLongestDeliveryIsNoLongerRenewed() {
        QueueItem<RelaySession> item = claimed("waiting", now + 10);
        QueueMutation<RelaySession> outcome = QueueMutation.reschedule(item, now + 60, "451 Try later");
        long overdue = item.getHeldClaimSinceEpochSeconds() + RelayQueueService.getMaxDeliverySeconds();

        RelayQueueService.renewClaims(queue, List.of(outcome), now);
        long renewed = item.getHeldClaimUntilEpochSeconds();
        assertTrue(renewed > now + 10, "An outcome waiting to be committed is renewed");

        RelayQueueService.renewClaims(queue, List.of(outcome), overdue);
        assertEquals(renewed, item.getHeldClaimUntilEpochSeconds(), "The claim is left to expire");
        assertEquals(renewed, queue.getByUID(item.getUid()).getClaimedUntilEpochSeconds());
    }

    @Test
    void aDeliveryWhoseClaimWasTakenOverIsNoLongerRenewed() throws Exception {
        QueueItem<RelaySession> item = claimed("taken", now + 10);
        CountDownLatch finish = new CountDownLatch(1);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var completion = new ExecutorCompletionService<RelayQueueWorkResult>(executor);
            try {
                assertTrue(RelayQueueService.dispatchClaimedItem(completion, limits, blockingWorker(finish),
                        item, now, 0).isEmpty());
                assertEquals(1, queue.releaseExpiredClaims(now + 10));
                assertEquals(1, queue.claimReady(1, now + 10, "other-node", now + 20).size());

                RelayQueueService.renewClaims(queue, List.of(), now);
                assertEquals(now + 10, item.getHeldClaimUntilEpochSeconds());
                assertEquals("other-node", queue.getByUID(item.getUid()).getClaimOwner());
                assertEquals(now + 20, queue.getByUID(item.getUid()).getClaimedUntilEpochSeconds());
                assertEquals(1.0, metrics.get("robin.queue.claim.lost").counter().count());

                // Once its renewal failed the delivery is dropped, even if the same claim comes back.
                assertEquals(1, queue.releaseExpiredClaims(now + 20));
                assertEquals(1, queue.claimReady(1, now + 20, OWNER, now + 10).size());
                RelayQueueService.renewClaims(queue, List.of(), now);
                assertEquals(now + 10, queue.getByUID(item.getUid()).getClaimedUntilEpochSeconds());
                assertEquals(1.0, metrics.get("robin.queue.claim.lost").counter().count(), "A dropped delivery is counted once");
            } finally {
                finish.countDown();
            }
            assertNotNull(completion.poll(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void aDeliveryRunningPastTheLongestAllowedIsNoLongerRenewed() throws Exception {
        QueueItem<RelaySession> item = claimed("hung", now + 10);
        CountDownLatch finish = new CountDownLatch(1);
        CountDownLatch begun = new CountDownLatch(1);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var completion = new ExecutorCompletionService<RelayQueueWorkResult>(executor);
            try {
                assertTrue(RelayQueueService.dispatchClaimedItem(completion, limits, blockingWorker(finish, begun),
                        item, now, 0).isEmpty());
                assertTrue(begun.await(5, TimeUnit.SECONDS));
                // Began at now, or a second later as the clock ticked.
                long overdue = now + 1 + RelayQueueService.getMaxDeliverySeconds();

                RelayQueueService.renewClaims(queue, List.of(), overdue - 2);
                long renewed = queue.getByUID(item.getUid()).getClaimedUntilEpochSeconds();
                assertTrue(renewed > now + 10, "A delivery is renewed until it runs too long");

                RelayQueueService.renewClaims(queue, List.of(), overdue);
                RelayQueueService.renewClaims(queue, List.of(), renewed);
                assertEquals(renewed, queue.getByUID(item.getUid()).getClaimedUntilEpochSeconds(),
                        "The claim is left to expire");
                assertEquals(1.0, metrics.get("robin.queue.delivery.overdue").counter().count());
                assertNull(metrics.find("robin.queue.claim.lost").counter(), "Its claim is given up, not lost");
            } finally {
                finish.countDown();
            }
            assertNotNull(completion.poll(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void aDeliveryIsTimedFromWhenItBeganNotFromWhenItWasHandedToTheWorkers() throws Exception {
        QueueItem<RelaySession> item = claimed("queued", now + 10);
        CountDownLatch finish = new CountDownLatch(1);
        CountDownLatch begun = new CountDownLatch(1);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var completion = new ExecutorCompletionService<RelayQueueWorkResult>(executor);
            long handedOver = now - RelayQueueService.getMaxDeliverySeconds() + 10;
            try {
                assertTrue(RelayQueueService.dispatchClaimedItem(completion, limits, blockingWorker(finish, begun),
                        item, handedOver, 0).isEmpty());
                assertTrue(begun.await(5, TimeUnit.SECONDS));

                RelayQueueService.renewClaims(queue, List.of(), now + 10);

                assertTrue(queue.getByUID(item.getUid()).getClaimedUntilEpochSeconds() > now + 10,
                        "A delivery that began just now is renewed, however long it waited for a worker");
                assertNull(metrics.find("robin.queue.delivery.overdue").counter());
            } finally {
                finish.countDown();
            }
            QueueMutation<RelaySession> outcome = completion.poll(5, TimeUnit.SECONDS).get().mutation();
            long held = item.getHeldClaimUntilEpochSeconds();
            RelayQueueService.renewClaims(queue, List.of(outcome), held);
            assertTrue(item.getHeldClaimUntilEpochSeconds() > held, "So is its outcome waiting to be committed");
        }
    }

    @Test
    void aDeliveryWaitingPastTheLongestAllowedForAWorkerIsNotStarted() throws Exception {
        QueueItem<RelaySession> running = claimed("running", now + 300);
        QueueItem<RelaySession> waiting = claimed("waiting", now + 300);
        CountDownLatch finish = new CountDownLatch(1);
        CountDownLatch begun = new CountDownLatch(1);
        AtomicInteger started = new AtomicInteger();
        try (var executor = Executors.newSingleThreadExecutor()) {
            var completion = new ExecutorCompletionService<RelayQueueWorkResult>(executor);
            RelayDequeue worker = new RelayDequeue(null) {
                @Override public RelayQueueWorkResult processClaimedItem(QueueItem<RelaySession> item, long time) {
                    started.incrementAndGet();
                    return blockingWorker(finish, begun).processClaimedItem(item, time);
                }
            };
            long max = RelayQueueService.getMaxDeliverySeconds();
            try {
                assertTrue(RelayQueueService.dispatchClaimedItem(completion, limits, worker, running, now, 0).isEmpty());
                assertTrue(begun.await(5, TimeUnit.SECONDS));
                long handedOver = now - 200;
                assertTrue(RelayQueueService.dispatchClaimedItem(completion, limits, worker, waiting, handedOver, 0)
                        .isEmpty());

                RelayQueueService.renewClaims(queue, List.of(), handedOver + max - 1);
                long renewed = queue.getByUID(waiting.getUid()).getClaimedUntilEpochSeconds();
                assertTrue(renewed > now + 300, "A delivery waiting for a worker keeps its claim meanwhile");

                RelayQueueService.renewClaims(queue, List.of(), handedOver + max);
                RelayQueueService.renewClaims(queue, List.of(), renewed - 150);
                assertEquals(renewed, queue.getByUID(waiting.getUid()).getClaimedUntilEpochSeconds(),
                        "Once it waited too long its claim is left to expire");
                assertTrue(queue.getByUID(running.getUid()).getClaimedUntilEpochSeconds() > renewed,
                        "The delivery running is still renewed");
            } finally {
                finish.countDown();
            }
            assertEquals(QueueMutationType.RESCHEDULE, completion.poll(5, TimeUnit.SECONDS).get().mutation().type());
            assertNull(completion.poll(5, TimeUnit.SECONDS).get(), "The delivery that waited is not started");
            assertEquals(1, started.get());
        }
    }

    @Test
    void aDeliveryWaitingForAWorkerWhoseClaimWasLostIsNotStarted() throws Exception {
        QueueItem<RelaySession> running = claimed("running", now + 300);
        QueueItem<RelaySession> waiting = claimed("waiting", now + 10);
        CountDownLatch finish = new CountDownLatch(1);
        CountDownLatch begun = new CountDownLatch(1);
        AtomicInteger started = new AtomicInteger();
        var executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(2));
        try {
            var completion = new ExecutorCompletionService<RelayQueueWorkResult>(executor);
            RelayDequeue worker = new RelayDequeue(null) {
                @Override public RelayQueueWorkResult processClaimedItem(QueueItem<RelaySession> item, long time) {
                    started.incrementAndGet();
                    begun.countDown();
                    return blockingWorker(finish).processClaimedItem(item, time);
                }
            };
            try {
                assertTrue(RelayQueueService.dispatchClaimedItem(completion, limits, worker, running, now, 0).isEmpty());
                assertTrue(RelayQueueService.dispatchClaimedItem(completion, limits, worker, waiting, now, 0).isEmpty());
                assertTrue(begun.await(5, TimeUnit.SECONDS));
                // The claim expired, as while the dispatcher stalled, and the item was claimed again.
                assertEquals(1, queue.releaseExpiredClaims(now + 10));
                assertEquals(1, queue.claimReady(1, now + 10, "other-node", now + 300).size());

                RelayQueueService.renewClaims(queue, List.of(), now + 10);
                assertEquals(1.0, metrics.get("robin.queue.claim.lost").counter().count());
            } finally {
                finish.countDown();
            }
            assertEquals(QueueMutationType.RESCHEDULE, completion.poll(5, TimeUnit.SECONDS).get().mutation().type());
            assertNull(completion.poll(5, TimeUnit.SECONDS).get(), "The delivery whose claim was lost is not started");
            assertEquals(1, started.get(), "Only the delivery already running was tried");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void aDeliveryWaitingForAWorkerWhoseClaimEndedIsNotStarted() throws Exception {
        // Not renewed while it waited, as while the queue cannot be reached, so another node may claim it.
        QueueItem<RelaySession> waiting = claimed("waiting", now - 1);
        AtomicInteger started = new AtomicInteger();
        try (var executor = Executors.newSingleThreadExecutor()) {
            var completion = new ExecutorCompletionService<RelayQueueWorkResult>(executor);
            RelayDequeue worker = new RelayDequeue(null) {
                @Override public RelayQueueWorkResult processClaimedItem(QueueItem<RelaySession> item, long time) {
                    started.incrementAndGet();
                    return null;
                }
            };
            assertTrue(RelayQueueService.dispatchClaimedItem(completion, limits, worker, waiting, now, 0).isEmpty());
            assertNull(completion.poll(5, TimeUnit.SECONDS).get());
            assertEquals(0, started.get(), "The delivery whose claim ended is not started");
        }
    }

    @Test
    void expiredClaimsAreReleasedWhileStorageIsShortOfSpace() {
        QueueItem<RelaySession> item = claimed("expired", now - 1);
        Object diskSafety = Config.getServer().getQueue().getMap().get("diskSafety");
        Config.getServer().getQueue().getMap().put("diskSafety", Map.of("enabled", true, "minUsableBytes", Long.MAX_VALUE));
        try {
            RelayQueueService.releaseExpiredClaims(queue, now);
        } finally {
            if (diskSafety == null) {
                Config.getServer().getQueue().getMap().remove("diskSafety");
            } else {
                Config.getServer().getQueue().getMap().put("diskSafety", diskSafety);
            }
        }
        assertEquals(QueueItemState.READY, queue.getByUID(item.getUid()).getState(),
                "Its item is delivered again, which frees space");
        assertEquals(1.0, metrics.get("robin.queue.claim.released").counter().count());
    }

    @Test
    void aStoppingNodeReleasesTheClaimsOfDeliveriesStillRunning() throws Exception {
        QueueItem<RelaySession> running = claimed("running", now + 300);
        QueueItem<RelaySession> finished = claimed("finished", now + 300);
        CountDownLatch finish = new CountDownLatch(1);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var completion = new ExecutorCompletionService<RelayQueueWorkResult>(executor);
            try {
                assertTrue(RelayQueueService.dispatchClaimedItem(completion, limits, blockingWorker(finish),
                        running, now, 0).isEmpty());

                RelayQueueService.releaseClaims(queue, now);

                assertEquals(QueueItemState.READY, queue.getByUID(running.getUid()).getState());
                assertEquals(QueueItemState.CLAIMED, queue.getByUID(finished.getUid()).getState(),
                        "An item no worker is delivering, such as one whose outcome waits, keeps its claim");
                assertEquals(1.0, metrics.get("robin.queue.claim.released").counter().count());
                var reclaimed = queue.claimReady(2, now, "other-node", now + 20);
                assertEquals(List.of(running.getUid()), reclaimed.stream().map(QueueItem::getUid).toList(),
                        "The released item can be claimed again at once");
            } finally {
                finish.countDown();
            }
            assertNotNull(completion.poll(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void aStoppingNodeStartsNoDeliveryWaitingForAWorkerAndReleasesItsClaim() throws Exception {
        QueueItem<RelaySession> running = claimed("running", now + 300);
        QueueItem<RelaySession> waiting = claimed("waiting", now + 300);
        CountDownLatch finish = new CountDownLatch(1);
        CountDownLatch begun = new CountDownLatch(1);
        AtomicInteger started = new AtomicInteger();
        var executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(2));
        try {
            var completion = new ExecutorCompletionService<RelayQueueWorkResult>(executor);
            RelayDequeue worker = new RelayDequeue(null) {
                @Override public RelayQueueWorkResult processClaimedItem(QueueItem<RelaySession> item, long time) {
                    started.incrementAndGet();
                    begun.countDown();
                    return blockingWorker(finish).processClaimedItem(item, time);
                }
            };
            try {
                assertTrue(RelayQueueService.dispatchClaimedItem(completion, limits, worker, running, now, 0).isEmpty());
                assertTrue(RelayQueueService.dispatchClaimedItem(completion, limits, worker, waiting, now, 0).isEmpty());
                assertTrue(begun.await(5, TimeUnit.SECONDS));

                RelayQueueService.stopUnstarted(queue, executor, now);

                assertEquals(QueueItemState.READY, queue.getByUID(waiting.getUid()).getState(),
                        "The claim of the delivery not started is handed back at once");
                assertEquals(QueueItemState.CLAIMED, queue.getByUID(running.getUid()).getState());
                var unstarted = completion.poll();
                assertNotNull(unstarted, "It completes at once, so the dispatcher does not wait for it");
                assertNull(unstarted.get(), "Without an outcome to commit");
            } finally {
                finish.countDown();
            }
            assertEquals(QueueMutationType.RESCHEDULE, completion.poll(5, TimeUnit.SECONDS).get().mutation().type());
            assertEquals(1, started.get(), "Only the delivery already running was tried");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void aStoppingNodeDoesNotReleaseAClaimItNoLongerHolds() throws Exception {
        QueueItem<RelaySession> item = claimed("lost", now + 10);
        CountDownLatch finish = new CountDownLatch(1);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var completion = new ExecutorCompletionService<RelayQueueWorkResult>(executor);
            try {
                assertTrue(RelayQueueService.dispatchClaimedItem(completion, limits, blockingWorker(finish),
                        item, now, 0).isEmpty());
                assertEquals(1, queue.releaseExpiredClaims(now + 10));
                assertEquals(1, queue.claimReady(1, now + 10, "other-node", now + 20).size());

                RelayQueueService.releaseClaims(queue, now + 10);

                assertEquals("other-node", queue.getByUID(item.getUid()).getClaimOwner());
                assertEquals(now + 20, queue.getByUID(item.getUid()).getClaimedUntilEpochSeconds());
            } finally {
                finish.countDown();
            }
            assertNotNull(completion.poll(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void aRejectedDeliveryIsNotRenewed() {
        QueueItem<RelaySession> item = claimed("rejected", now + 10);
        var executor = Executors.newSingleThreadExecutor();
        executor.shutdown();

        var result = RelayQueueService.dispatchClaimedItem(new ExecutorCompletionService<>(executor), limits,
                blockingWorker(new CountDownLatch(0)), item, now, 0);
        assertEquals(QueueMutationType.RESCHEDULE, result.orElseThrow().mutation().type());

        RelayQueueService.renewClaims(queue, List.of(), now);
        assertEquals(now + 10, queue.getByUID(item.getUid()).getClaimedUntilEpochSeconds());
    }

    @Test
    void anExtensionAppliedWhoseReplyWasLostIsHeld() {
        queue.close();
        Factories.setQueueDatabase(() -> new InMemoryQueueDatabase<>() {
            @Override
            public synchronized boolean extendClaim(QueueItem<RelaySession> item, long claimUntil) {
                long held = item.getHeldClaimUntilEpochSeconds();
                super.extendClaim(item, claimUntil);
                item.renewHeldClaim(held);
                throw new IllegalStateException("Read timed out");
            }
        });
        try {
            queue = PersistentQueue.getInstance();
            QueueItem<RelaySession> item = claimed("lost-reply", now + 10);
            QueueMutation<RelaySession> outcome = QueueMutation.reschedule(item, now + 60, "451 Try later");

            RelayQueueService.renewClaims(queue, List.of(outcome), now);

            long extended = queue.getByUID(item.getUid()).getClaimedUntilEpochSeconds();
            assertTrue(extended > now + 10, "The extension was applied");
            assertEquals(extended, item.getHeldClaimUntilEpochSeconds(), "The claim is held as extended");
            assertEquals(1.0, metrics.get("robin.queue.claim.renewal.error").counter().count());
            assertEquals(Set.of(), queue.applyMutations(new QueueMutationBatch<>(List.of(outcome), List.of())),
                    "The outcome is committed under the extended claim");
        } finally {
            queue.close();
            Factories.setQueueDatabase(null);
            queue = PersistentQueue.getInstance();
        }
    }

    @Test
    void anExtensionAppliedWhileTheQueueDidNotAnswerIsHeldOnceItDoes() throws Exception {
        AtomicBoolean down = new AtomicBoolean(true);
        useQueue(new InMemoryQueueDatabase<>() {
            @Override
            public synchronized boolean extendClaim(QueueItem<RelaySession> item, long claimUntil) {
                if (!down.get()) return super.extendClaim(item, claimUntil);
                // Applied, but neither its answer nor a read of the row arrives.
                long held = item.getHeldClaimUntilEpochSeconds();
                super.extendClaim(item, claimUntil);
                item.renewHeldClaim(held);
                throw new IllegalStateException("Read timed out");
            }

            @Override
            public synchronized QueueItem<RelaySession> getByUID(String uid) {
                if (down.get()) throw new IllegalStateException("Connection is not available");
                return super.getByUID(uid);
            }
        });
        try {
            QueueItem<RelaySession> item = claimed("applied-unanswered", now + 10);
            CountDownLatch finish = new CountDownLatch(1);
            try (var executor = Executors.newFixedThreadPool(1)) {
                var completion = new ExecutorCompletionService<RelayQueueWorkResult>(executor);
                try {
                    assertTrue(RelayQueueService.dispatchClaimedItem(completion, limits, blockingWorker(finish),
                            item, now, 0).isEmpty());

                    RelayQueueService.renewClaims(queue, List.of(), now);
                    assertEquals(now + 10, item.getHeldClaimUntilEpochSeconds(), "Not known to be extended");

                    down.set(false);
                    RelayQueueService.renewClaims(queue, List.of(), now + 1);
                    long extended = queue.getByUID(item.getUid()).getClaimedUntilEpochSeconds();
                    assertTrue(extended > now + 10, "The extension was applied");
                    assertEquals(extended, item.getHeldClaimUntilEpochSeconds(), "The claim is held as extended");
                    assertNull(metrics.find("robin.queue.claim.lost").counter(), "The claim is not taken as lost");
                    assertEquals(Set.of(), queue.applyMutations(new QueueMutationBatch<>(
                                    List.of(QueueMutation.reschedule(item, now + 60, "451 Try later")), List.of())),
                            "The outcome is committed under the extended claim");
                } finally {
                    finish.countDown();
                }
                assertNotNull(completion.poll(5, TimeUnit.SECONDS));
            }
        } finally {
            restoreQueue();
        }
    }

    @Test
    void aQueueThatDoesNotAnswerIsTriedOnceARound() throws Exception {
        AtomicBoolean down = new AtomicBoolean();
        AtomicInteger extensions = new AtomicInteger();
        useQueue(new InMemoryQueueDatabase<>() {
            @Override
            public synchronized boolean extendClaim(QueueItem<RelaySession> item, long claimUntil) {
                extensions.incrementAndGet();
                if (down.get()) throw new IllegalStateException("Connection is not available");
                return super.extendClaim(item, claimUntil);
            }

            @Override
            public synchronized QueueItem<RelaySession> getByUID(String uid) {
                if (down.get()) throw new IllegalStateException("Connection is not available");
                return super.getByUID(uid);
            }
        });
        try {
            QueueItem<RelaySession> first = claimed("first", now + 10);
            QueueItem<RelaySession> second = claimed("second", now + 10);
            QueueItem<RelaySession> waiting = claimed("waiting", now + 10);
            QueueMutation<RelaySession> outcome = QueueMutation.reschedule(waiting, now + 60, "451 Try later");
            CountDownLatch finish = new CountDownLatch(1);
            try (var executor = Executors.newFixedThreadPool(2)) {
                var completion = new ExecutorCompletionService<RelayQueueWorkResult>(executor);
                try {
                    assertTrue(RelayQueueService.dispatchClaimedItem(completion, limits, blockingWorker(finish),
                            first, now, 0).isEmpty());
                    assertTrue(RelayQueueService.dispatchClaimedItem(completion, limits, blockingWorker(finish),
                            second, now, 0).isEmpty());
                    down.set(true);

                    RelayQueueService.renewClaims(queue, List.of(outcome), now);
                    assertEquals(1, extensions.get(), "The others wait for the next round");
                    assertNull(metrics.find("robin.queue.claim.lost").counter(), "No claim is taken as lost");

                    down.set(false);
                    RelayQueueService.renewClaims(queue, List.of(outcome), now);
                    assertEquals(4, extensions.get());
                    for (QueueItem<RelaySession> item : List.of(first, second, waiting)) {
                        assertTrue(item.getHeldClaimUntilEpochSeconds() > now + 10, "Renewed once it answers");
                    }
                } finally {
                    finish.countDown();
                }
                assertNotNull(completion.poll(5, TimeUnit.SECONDS));
                assertNotNull(completion.poll(5, TimeUnit.SECONDS));
            }
        } finally {
            restoreQueue();
        }
    }

    @Test
    void aClaimTheQueueRefusesToExtendLeavesTheOthersRenewed() {
        useQueue(new InMemoryQueueDatabase<>() {
            @Override
            public synchronized boolean extendClaim(QueueItem<RelaySession> item, long claimUntil) {
                if ("refused".equals(item.getPayload().getSession().getUID())) {
                    throw new IllegalStateException("Lock wait timeout exceeded");
                }
                return super.extendClaim(item, claimUntil);
            }
        });
        try {
            QueueItem<RelaySession> refused = claimed("refused", now + 10);
            QueueItem<RelaySession> other = claimed("other", now + 10);

            RelayQueueService.renewClaims(queue, List.of(
                    QueueMutation.reschedule(refused, now + 60, "451 Try later"),
                    QueueMutation.reschedule(other, now + 60, "451 Try later")), now);

            assertEquals(now + 10, refused.getHeldClaimUntilEpochSeconds());
            assertTrue(other.getHeldClaimUntilEpochSeconds() > now + 10, "The queue answers, so the rest are renewed");
        } finally {
            restoreQueue();
        }
    }

    @Test
    void aStoppingNodeLeavesClaimsToExpireOnceTheQueueDoesNotAnswer() throws Exception {
        AtomicInteger releases = new AtomicInteger();
        AtomicBoolean down = new AtomicBoolean();
        useQueue(new InMemoryQueueDatabase<>() {
            @Override
            public synchronized boolean extendClaim(QueueItem<RelaySession> item, long claimUntil) {
                if (down.get()) {
                    releases.incrementAndGet();
                    throw new IllegalStateException("Connection is not available");
                }
                return super.extendClaim(item, claimUntil);
            }
        });
        try {
            QueueItem<RelaySession> first = claimed("first", now + 300);
            QueueItem<RelaySession> second = claimed("second", now + 300);
            CountDownLatch finish = new CountDownLatch(1);
            try (var executor = Executors.newFixedThreadPool(2)) {
                var completion = new ExecutorCompletionService<RelayQueueWorkResult>(executor);
                try {
                    assertTrue(RelayQueueService.dispatchClaimedItem(completion, limits, blockingWorker(finish),
                            first, now, 0).isEmpty());
                    assertTrue(RelayQueueService.dispatchClaimedItem(completion, limits, blockingWorker(finish),
                            second, now, 0).isEmpty());
                    down.set(true);

                    RelayQueueService.releaseClaims(queue, now);
                    assertEquals(1, releases.get(), "Shutdown does not wait on each claim in turn");
                } finally {
                    finish.countDown();
                }
                assertNotNull(completion.poll(5, TimeUnit.SECONDS));
                assertNotNull(completion.poll(5, TimeUnit.SECONDS));
            }
        } finally {
            restoreQueue();
        }
    }

    private void useQueue(QueueDatabase<RelaySession> database) {
        queue.close();
        Factories.setQueueDatabase(() -> database);
        queue = PersistentQueue.getInstance();
    }

    private void restoreQueue() {
        queue.close();
        Factories.setQueueDatabase(null);
        queue = PersistentQueue.getInstance();
    }

    private QueueItem<RelaySession> claimed(String uid, long claimUntil) {
        queue.enqueue(new RelaySession(new Session().setUID(uid).setMx(List.of("mx.example")).setPort(25))
                .setProtocol("mx"));
        return queue.claimReady(1, Instant.now().getEpochSecond() + 1, OWNER, claimUntil).getFirst();
    }

    private RelayDequeue blockingWorker(CountDownLatch finish) {
        return blockingWorker(finish, new CountDownLatch(1));
    }

    private RelayDequeue blockingWorker(CountDownLatch finish, CountDownLatch begun) {
        return new RelayDequeue(null) {
            @Override public RelayQueueWorkResult processClaimedItem(QueueItem<RelaySession> item, long time) {
                begun.countDown();
                try {
                    assertTrue(finish.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return new RelayQueueWorkResult(QueueMutation.reschedule(item, now + 60, "451 Try later"),
                        List.of(), List.of());
            }
        };
    }
}
