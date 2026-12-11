package com.mimecast.robin.queue;

import com.mimecast.robin.config.ConfigLoader;
import com.mimecast.robin.smtp.session.Session;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Claim renewal by the dispatcher: a delivery keeps its claim while it runs and until its outcome is
 * committed, and only while it still holds that claim.
 */
@Isolated
class RelayClaimRenewalTest {
    private static final String OWNER = "robin-renewal-test";

    private PersistentQueue<RelaySession> queue;
    private final DestinationConcurrency limits = new DestinationConcurrency(10, 5);
    private final long now = Instant.now().getEpochSecond();

    @BeforeEach
    void setUp() throws Exception {
        ConfigLoader.load("src/test/resources/cfg/");
        queue = PersistentQueue.getInstance();
        queue.clear();
    }

    @AfterEach
    void tearDown() {
        queue.clear();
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
        }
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

                // Once its renewal failed the delivery is dropped, even if the same claim comes back.
                assertEquals(1, queue.releaseExpiredClaims(now + 20));
                assertEquals(1, queue.claimReady(1, now + 20, OWNER, now + 10).size());
                RelayQueueService.renewClaims(queue, List.of(), now);
                assertEquals(now + 10, queue.getByUID(item.getUid()).getClaimedUntilEpochSeconds());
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

    private QueueItem<RelaySession> claimed(String uid, long claimUntil) {
        queue.enqueue(new RelaySession(new Session().setUID(uid).setMx(List.of("mx.example")).setPort(25))
                .setProtocol("mx"));
        return queue.claimReady(1, Instant.now().getEpochSecond() + 1, OWNER, claimUntil).getFirst();
    }

    private RelayDequeue blockingWorker(CountDownLatch finish) {
        return new RelayDequeue(null) {
            @Override public RelayQueueWorkResult processClaimedItem(QueueItem<RelaySession> item, long time) {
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
