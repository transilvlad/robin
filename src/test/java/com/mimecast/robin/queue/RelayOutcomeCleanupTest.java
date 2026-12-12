package com.mimecast.robin.queue;

import com.mimecast.robin.config.ConfigLoader;
import com.mimecast.robin.main.Factories;
import com.mimecast.robin.metrics.MetricsRegistry;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.session.Session;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Files of committed outcomes are removed by the dispatcher, while a discarded outcome keeps the
 * item's files for its next attempt and removes only the notifications that were not queued.
 */
@Isolated
class RelayOutcomeCleanupTest {
    private static final String OWNER = "robin-cleanup-test";

    @TempDir
    Path directory;

    private PersistentQueue<RelaySession> queue;
    private final QueueMutationBatch.Builder<RelaySession> mutations = QueueMutationBatch.builder();
    private final List<RelayQueueService.PendingCleanup> cleanups = new ArrayList<>();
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
    void aCommittedOutcomeRemovesTheMessageFilesAndQueuesItsNotification() throws Exception {
        Path message = file("message.eml");
        Path notification = file("notification.eml");
        long now = Instant.now().getEpochSecond() + 1;
        QueueItem<RelaySession> item = claimed(message, now, now + 300);

        assertTrue(RelayQueueService.collectResult(mutations, cleanups, new RelayQueueWorkResult(
                QueueMutation.dead(item, "550 Rejected"), List.of(relay(notification)), List.of(message)), 0L));
        assertTrue(RelayQueueService.flushMutations(queue, mutations, cleanups));

        assertEquals(QueueItemState.DEAD, queue.getByUID(item.getUid()).getState());
        assertFalse(Files.exists(message), "The delivered message's file is removed");
        assertTrue(Files.exists(notification), "The queued notification keeps its file");
        assertNull(metrics.find("robin.queue.outcome.discarded").counter(), "No outcome is discarded");
        assertEquals(1, queue.size(), "The notification is queued");
    }

    @Test
    void aDiscardedOutcomeKeepsTheMessageFilesAndRemovesItsNotification() throws Exception {
        Path message = file("message.eml");
        Path notification = file("notification.eml");
        long now = Instant.now().getEpochSecond() + 1;
        QueueItem<RelaySession> item = claimed(message, now, now + 10);
        assertEquals(1, queue.releaseExpiredClaims(now + 10));
        assertEquals(1, queue.claimReady(1, now + 10, "other-node", now + 300).size());

        assertTrue(RelayQueueService.collectResult(mutations, cleanups, new RelayQueueWorkResult(
                QueueMutation.dead(item, "550 Rejected"), List.of(relay(notification)), List.of(message)), 0L));
        assertTrue(RelayQueueService.flushMutations(queue, mutations, cleanups));

        QueueItem<RelaySession> stored = queue.getByUID(item.getUid());
        assertEquals(QueueItemState.CLAIMED, stored.getState());
        assertEquals("other-node", stored.getClaimOwner());
        assertTrue(Files.exists(message), "The next attempt still needs the message's file");
        assertFalse(Files.exists(notification), "The notification that was not queued is removed");
        assertEquals(1, queue.size(), "The notification is not queued");
        assertEquals(1.0, metrics.get("robin.queue.outcome.discarded").counter().count());
    }

    @Test
    void outcomesOfOneItemFromTwoClaimsEachKeepTheirOwnNotifications() throws Exception {
        Path message = file("message.eml");
        Path late = file("late.eml");
        Path current = file("current.eml");
        long now = Instant.now().getEpochSecond() + 1;
        QueueItem<RelaySession> first = claimed(message, now, now + 10);
        assertEquals(1, queue.releaseExpiredClaims(now + 10));
        QueueItem<RelaySession> second = queue.claimReady(1, now + 10, OWNER, now + 300).getFirst();

        // The first claim's worker returns after the second claim's, in the same flush.
        assertTrue(RelayQueueService.collectResult(mutations, cleanups, new RelayQueueWorkResult(
                QueueMutation.reschedule(second, now + 600, "451 Later"), List.of(relay(current)), List.of()), 0L));
        assertTrue(RelayQueueService.collectResult(mutations, cleanups, new RelayQueueWorkResult(
                QueueMutation.dead(first, "550 Rejected"), List.of(relay(late)), List.of(message)), 0L));
        assertTrue(RelayQueueService.flushMutations(queue, mutations, cleanups));

        QueueItem<RelaySession> stored = queue.getByUID(first.getUid());
        assertEquals(QueueItemState.READY, stored.getState());
        assertEquals(now + 600, stored.getNextAttemptAtEpochSeconds(), "The current claim's outcome is applied");
        assertEquals(2, queue.size(), "The current outcome's notification is queued");
        assertTrue(Files.exists(current), "The queued notification keeps its file");
        assertFalse(Files.exists(late), "The discarded outcome's notification is removed");
        assertTrue(Files.exists(message), "The next attempt still needs the message's file");
        assertEquals(1.0, metrics.get("robin.queue.outcome.discarded").counter().count());
        assertTrue(mutations.isEmpty());
        assertTrue(cleanups.isEmpty());
    }

    @Test
    void aFailedCommitKeepsOnlyTheOutcomesNotYetApplied() throws Exception {
        queue.close();
        InMemoryQueueDatabase<RelaySession> database = new InMemoryQueueDatabase<>() {
            private int commits;

            @Override
            public Set<String> applyMutations(QueueMutationBatch<RelaySession> batch) {
                if (++commits == 2) {
                    throw new IllegalStateException("Connection lost");
                }
                return super.applyMutations(batch);
            }
        };
        Factories.setQueueDatabase(() -> database);
        try {
            queue = PersistentQueue.getInstance();
            Path notification = file("notification.eml");
            long now = Instant.now().getEpochSecond() + 1;
            QueueItem<RelaySession> item = claimed(file("message.eml"), now, now + 300);
            assertTrue(RelayQueueService.collectResult(mutations, cleanups, new RelayQueueWorkResult(
                    QueueMutation.dead(item, "550 Rejected"), List.of(), List.of()), 0L));
            assertTrue(RelayQueueService.collectResult(mutations, cleanups, new RelayQueueWorkResult(
                    QueueMutation.reschedule(item, now + 600, "451 Later"), List.of(relay(notification)),
                    List.of()), 0L));

            assertTrue(RelayQueueService.flushMutations(queue, mutations, cleanups), "The first outcome is committed");
            assertEquals(QueueItemState.DEAD, queue.getByUID(item.getUid()).getState());
            assertEquals(1, mutations.size(), "Only the outcome not yet applied waits");
            assertEquals(1, cleanups.size());
            assertTrue(Files.exists(notification));

            assertTrue(RelayQueueService.flushMutations(queue, mutations, cleanups));
            assertEquals(QueueItemState.DEAD, queue.getByUID(item.getUid()).getState(),
                    "The second outcome no longer holds the claim");
            assertFalse(Files.exists(notification), "The discarded outcome's notification is removed");
            assertTrue(mutations.isEmpty());
            assertTrue(cleanups.isEmpty());
        } finally {
            queue.close();
            Factories.setQueueDatabase(null);
            queue = PersistentQueue.getInstance();
        }
    }

    @Test
    void aFailedCommitThatWasAppliedKeepsItsQueuedNotification() throws Exception {
        usingQueueWhoseFirstReplyIsLost();
        try {
            Path message = file("message.eml");
            Path notification = file("notification.eml");
            long now = Instant.now().getEpochSecond() + 1;
            QueueItem<RelaySession> item = claimed(message, now, now + 300);
            RelaySession bounce = relay(notification);
            assertTrue(RelayQueueService.collectResult(mutations, cleanups, new RelayQueueWorkResult(
                    QueueMutation.dead(item, "550 Rejected"), List.of(bounce), List.of(message)), 0L));

            assertFalse(RelayQueueService.flushMutations(queue, mutations, cleanups), "The commit's reply is lost");
            assertTrue(RelayQueueService.flushMutations(queue, mutations, cleanups));

            assertEquals(QueueItemState.DEAD, queue.getByUID(item.getUid()).getState());
            assertNotNull(queue.getByUID(bounce.getUID()), "The first commit queued the notification");
            assertEquals(1, queue.size(), "The notification is queued once");
            assertTrue(Files.exists(notification), "The queued notification keeps its file");
            assertFalse(Files.exists(message), "The applied outcome's files are removed");
            assertTrue(mutations.isEmpty());
            assertTrue(cleanups.isEmpty());
        } finally {
            restoreQueue();
        }
    }

    @Test
    void aFailedCommitThatWasAppliedRemovesTheDeliveredMessageFiles() throws Exception {
        usingQueueWhoseFirstReplyIsLost();
        try {
            Path message = file("message.eml");
            long now = Instant.now().getEpochSecond() + 1;
            QueueItem<RelaySession> item = claimed(message, now, now + 300);
            assertTrue(RelayQueueService.collectResult(mutations, cleanups, new RelayQueueWorkResult(
                    QueueMutation.acknowledge(item), List.of(), List.of(message)), 0L));

            assertFalse(RelayQueueService.flushMutations(queue, mutations, cleanups), "The commit's reply is lost");
            assertTrue(RelayQueueService.flushMutations(queue, mutations, cleanups));

            assertNull(queue.getByUID(item.getUid()));
            assertFalse(Files.exists(message), "The delivered message's file is removed");
            assertTrue(cleanups.isEmpty());
        } finally {
            restoreQueue();
        }
    }

    /**
     * Uses a queue that applies its first commit but fails to reply, as when the reply times out.
     */
    private void usingQueueWhoseFirstReplyIsLost() {
        queue.close();
        Factories.setQueueDatabase(() -> new InMemoryQueueDatabase<>() {
            private boolean replied;

            @Override
            public Set<String> applyMutations(QueueMutationBatch<RelaySession> batch) {
                Set<String> stale = super.applyMutations(batch);
                if (!replied) {
                    replied = true;
                    throw new IllegalStateException("Read timed out");
                }
                return stale;
            }
        });
        queue = PersistentQueue.getInstance();
    }

    private void restoreQueue() {
        queue.close();
        Factories.setQueueDatabase(null);
        queue = PersistentQueue.getInstance();
    }

    private QueueItem<RelaySession> claimed(Path message, long now, long claimUntil) {
        queue.enqueue(relay(message));
        return queue.claimReady(1, now, OWNER, claimUntil).getFirst();
    }

    private RelaySession relay(Path file) {
        MessageEnvelope envelope = new MessageEnvelope();
        envelope.setMail("author@example.com");
        envelope.setRcpts(new ArrayList<>(List.of("one@example.net")));
        envelope.setFile(file.toString());
        Session session = new Session();
        session.addEnvelope(envelope);
        return new RelaySession(session).setProtocol("mx");
    }

    private Path file(String name) throws Exception {
        return Files.writeString(directory.resolve(name), "Subject: test\r\n\r\nbody\r\n");
    }
}
