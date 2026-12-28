package com.mimecast.robin.queue;

import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.smtp.session.Session;
import com.mimecast.robin.smtp.transaction.EnvelopeTransactionList;
import com.mimecast.robin.smtp.transaction.SessionTransactionList;
import com.mimecast.robin.storage.PooledLmtpDelivery;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for RelayDequeue class.
 * <p>Uses the in-memory queue database from test configuration.
 */
@Isolated
class RelayDequeueTest {

    @TempDir
    Path tempDir;

    private PersistentQueue<RelaySession> testQueue;
    private RelayDequeue relayDequeue;

    @BeforeEach
    void setUp() {
        testQueue = PersistentQueue.getInstance();
        testQueue.clear();
        relayDequeue = new TestRelayDequeue(testQueue, null);
    }

    @AfterEach
    void tearDown() {
        if (testQueue != null) {
            testQueue.clear();
            testQueue.close();
        }
    }

    @Test
    void testProcessClaimedItemAcknowledgesMissingSession() {
        RelaySession relaySession = new RelaySession(null);
        testQueue.enqueue(relaySession);
        QueueItem<RelaySession> claimed = claimSingle(relaySession.getUID());

        RelayQueueWorkResult result = relayDequeue.processClaimedItem(claimed, Instant.now().getEpochSecond());

        assertNotNull(result);
        assertEquals(QueueMutationType.ACK, result.mutation().type());
        assertTrue(result.newItems().isEmpty());
        assertTrue(result.cleanupPaths().isEmpty());

        testQueue.applyMutations(new QueueMutationBatch<>(List.of(result.mutation()), result.newItems()));
        assertEquals(0, testQueue.size());
        assertNull(testQueue.getByUID(relaySession.getUID()));
    }

    @Test
    void testProcessClaimedItemAcknowledgesFullyDeliveredSession() {
        RelaySession relaySession = relaySessionWithEnvelope("success", List.of("tony@example.com"));
        relayDequeue = new TestRelayDequeue(testQueue, session -> {
            EnvelopeTransactionList delivered = new EnvelopeTransactionList();
            delivered.addTransaction("DATA", "250 Delivered");
            session.getSession().getSessionTransactionList().addEnvelope(delivered);
        });
        testQueue.enqueue(relaySession);
        QueueItem<RelaySession> claimed = claimSingle(relaySession.getUID());

        RelayQueueWorkResult result = relayDequeue.processClaimedItem(claimed, Instant.now().getEpochSecond());

        assertEquals(QueueMutationType.ACK, result.mutation().type());
        assertTrue(result.newItems().isEmpty());
        testQueue.applyMutations(new QueueMutationBatch<>(List.of(result.mutation()), result.newItems()));
        relayDequeue.deleteEnvelopeFiles(result.cleanupPaths());

        assertEquals(0, testQueue.size());
        assertNull(testQueue.getByUID(relaySession.getUID()));
    }

    @Test
    void testProcessClaimedItemUsesPooledLmtpDeliveryForLmtpProtocol() {
        RelaySession relaySession = relaySessionWithEnvelope("lmtp-success", List.of("tony@example.com"));
        relaySession.setProtocol("lmtp");
        TestPooledLmtpDelivery pooledDelivery = new TestPooledLmtpDelivery();
        relayDequeue = new RelayDequeue(testQueue, pooledDelivery);
        testQueue.enqueue(relaySession);
        QueueItem<RelaySession> claimed = claimSingle(relaySession.getUID());

        RelayQueueWorkResult result = relayDequeue.processClaimedItem(claimed, Instant.now().getEpochSecond());

        assertEquals(1, pooledDelivery.invocations);
        assertEquals(QueueMutationType.ACK, result.mutation().type());
        testQueue.applyMutations(new QueueMutationBatch<>(List.of(result.mutation()), result.newItems()));
        assertEquals(0, testQueue.size());
        assertNull(testQueue.getByUID(relaySession.getUID()));
    }

    @Test
    void testProcessClaimedItemReschedulesRetryableFailure() {
        RelaySession relaySession = relaySessionWithEnvelope("retry", List.of("tony@example.com", "pepper@example.com"));
        relayDequeue = new TestRelayDequeue(testQueue, session -> {
            EnvelopeTransactionList envTxList = new EnvelopeTransactionList();
            envTxList.addTransaction("RCPT", "RCPT TO:<tony@example.com>", "451 4.7.1 Try again later", true);
            envTxList.addTransaction("RCPT", "RCPT TO:<pepper@example.com>", "250 OK");
            envTxList.addTransaction("DATA", "250 Delivered");
            session.getSession().getSessionTransactionList().addEnvelope(envTxList);
        });
        testQueue.enqueue(relaySession);
        long now = Instant.now().getEpochSecond();
        QueueItem<RelaySession> claimed = claimSingle(relaySession.getUID());

        RelayQueueWorkResult result = relayDequeue.processClaimedItem(claimed, now);

        assertEquals(QueueMutationType.RESCHEDULE, result.mutation().type());
        assertTrue(result.newItems().isEmpty());
        testQueue.applyMutations(new QueueMutationBatch<>(List.of(result.mutation()), result.newItems()));
        relayDequeue.deleteEnvelopeFiles(result.cleanupPaths());

        QueueItem<RelaySession> updated = testQueue.getByUID(relaySession.getUID());
        assertNotNull(updated);
        assertEquals(1, testQueue.size());
        assertEquals(QueueItemState.READY, updated.getState());
        assertEquals(1, updated.getRetryCount());
        assertEquals(1, updated.getPayload().getRetryCount());
        assertTrue(updated.getNextAttemptAtEpochSeconds() > now);
        assertEquals(List.of("tony@example.com"), updated.getPayload().getSession().getEnvelopes().getFirst().getRcpts());
    }

    @Test
    void testProcessClaimedItemMarksDeadWhenRetryLimitIsReached() {
        RelaySession relaySession = relaySessionWithEnvelope("dead", List.of("tony@example.com"));
        for (int i = 0; i < relaySession.getMaxRetryCount(); i++) {
            relaySession.bumpRetryCount();
        }

        TestRelayDequeue testRelayDequeue = new TestRelayDequeue(testQueue, session -> {
            EnvelopeTransactionList envTxList = new EnvelopeTransactionList();
            envTxList.addTransaction("RCPT", "RCPT TO:<tony@example.com>", "550 Mailbox unavailable", true);
            session.getSession().getSessionTransactionList().addEnvelope(envTxList);
        });
        relayDequeue = testRelayDequeue;

        testQueue.enqueue(relaySession);
        QueueItem<RelaySession> claimed = claimSingle(relaySession.getUID());

        RelayQueueWorkResult result = relayDequeue.processClaimedItem(claimed, Instant.now().getEpochSecond());

        assertEquals(QueueMutationType.DEAD, result.mutation().type());
        assertTrue(result.cleanupPaths().isEmpty());
        testQueue.applyMutations(new QueueMutationBatch<>(List.of(result.mutation()), result.newItems()));

        QueueItem<RelaySession> updated = testQueue.getByUID(relaySession.getUID());
        assertNotNull(updated);
        assertEquals(0, testQueue.size());
        assertEquals(QueueItemState.DEAD, updated.getState());
        assertEquals(1, testQueue.stats().deadCount());
    }

    @Test
    void anUnsetRelayRetryCountFollowsTheRetrySchedule() {
        var server = Config.getServer().getMap();
        Object queue = server.put("queue", java.util.Map.of("retry", java.util.Map.of("totalRetries", 500L)));
        Object relay = server.put("relay", java.util.Map.of());
        try {
            assertEquals(500, new RelaySession(createTestSession()).getMaxRetryCount());
            server.put("relay", java.util.Map.of("maxRetryCount", 40L));
            assertEquals(40, new RelaySession(createTestSession()).getMaxRetryCount());
        } finally {
            if (queue == null) server.remove("queue"); else server.put("queue", queue);
            if (relay == null) server.remove("relay"); else server.put("relay", relay);
        }
    }

    @Test
    void unsetMailboxRetryCountsFollowTheRetrySchedule() {
        var server = Config.getServer().getMap();
        Object queue = server.put("queue", java.util.Map.of("retry", java.util.Map.of("totalRetries", 500L)));
        Object dovecot = server.put("dovecot", java.util.Map.of());
        Object stalwart = server.put("stalwart", java.util.Map.of());
        try {
            assertEquals(500, new RelaySession(createTestSession()).setProtocol("dovecot-lda").getMaxRetryCount());
            assertEquals(500, new RelaySession(createTestSession()).setProtocol("stalwart-direct").getMaxRetryCount());
            server.put("dovecot", java.util.Map.of("maxRetryCount", 40L));
            server.put("stalwart", java.util.Map.of("maxRetryCount", 30L));
            assertEquals(40, new RelaySession(createTestSession()).setProtocol("dovecot-lda").getMaxRetryCount());
            assertEquals(30, new RelaySession(createTestSession()).setProtocol("stalwart-direct").getMaxRetryCount());
        } finally {
            if (queue == null) server.remove("queue"); else server.put("queue", queue);
            if (dovecot == null) server.remove("dovecot"); else server.put("dovecot", dovecot);
            if (stalwart == null) server.remove("stalwart"); else server.put("stalwart", stalwart);
        }
    }

    @Test
    void aDeliveryWhoseServerGreetedLetsMoreDeliveriesToItsDestinationRun() throws Exception {
        var limits = new DestinationConcurrency(0, 5, null, 1);
        var greeted = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var dequeue = new TestRelayDequeue(testQueue, attempted -> {
            attempted.getSession().getReplyListener().run();
            greeted.countDown();
            try {
                finish.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            attempted.getSession().getSessionTransactionList().addTransaction("SMTP", "451 Try later", true);
        });
        var executor = Executors.newSingleThreadExecutor();
        try {
            RelaySession session = relaySessionWithEnvelope("greeted", List.of("user@slow.example"));
            session.setProtocol("mx").getSession().setMx(List.of("slow.example"));
            long now = Instant.now().getEpochSecond();
            var item = QueueItem.restore(session.getUID(), now, session);
            assertTrue(RelayQueueService.dispatchClaimedItem(new ExecutorCompletionService<>(executor), limits, dequeue,
                    item, now, 0).isEmpty(), "Dispatched to a worker");
            assertTrue(greeted.await(10, TimeUnit.SECONDS));
            try (var next = limits.tryAcquire(QueueItem.restore("next", now, session), now, 0).orElseThrow()) {
                assertNotNull(next, "The running delivery got its greeting, so its destination answers");
            }
        } finally {
            finish.countDown();
            executor.shutdown();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void maximumQueueAgeExpiresExactlyAtBoundaryWithoutAnotherNetworkAttempt() {
        var retry = Config.getServer().getMap();
        Object previous = retry.put("queue", java.util.Map.of("retry", java.util.Map.of("maxAgeSeconds", 432000L)));
        try {
            RelaySession session = relaySessionWithEnvelope("expired", List.of("tony@example.com"));
            session.setProtocol("mx").getSession().setMx(List.of("hot.example"));
            session.getSession().getEnvelopes().getFirst().setMail("");
            long now = Instant.now().getEpochSecond();
            QueueItem<RelaySession> item = QueueItem.restore(session.getUID(), now - 432000, session);
            var destinationLimits = new DestinationConcurrency(1, 5);
            var occupied = destinationLimits.tryAcquire(QueueItem.restore("occupied", now, session), now, 0).orElseThrow();
            var dequeue = new RelayDequeue(testQueue) {
                @Override void attemptDelivery(RelaySession ignored) {
                    throw new AssertionError("Expired mail must not make another network attempt");
                }
            };
            RelayQueueWorkResult result;
            try (occupied; var terminal = destinationLimits.tryAcquire(item, now, 432000).orElseThrow()) {
                result = dequeue.processClaimedItem(item, now);
                assertEquals(1, destinationLimits.activeDestinations());
            }
            assertEquals(QueueMutationType.DEAD, result.mutation().type());
            assertEquals("554 5.4.7 Delivery time expired", result.mutation().lastError());
            assertTrue(result.newItems().isEmpty(), "A null-sender message must not generate a DSN");
        } finally {
            if (previous == null) retry.remove("queue"); else retry.put("queue", previous);
        }
    }

    @Test
    void expirationGeneratesActualNullSenderDsnToOriginalReversePathWithAgeStatus() throws Exception {
        var config = Config.getServer().getMap();
        Object previous = config.put("queue", java.util.Map.of("retry", java.util.Map.of("maxAgeSeconds", 60L)));
        RelayQueueWorkResult result = null;
        try {
            RelaySession session = relaySessionWithEnvelope("age-dsn", List.of("target@example.net"));
            session.setProtocol("mx").getSession().setMx(List.of("hot.example"));
            session.getSession().getEnvelopes().getFirst().setMail("author@example.com");
            long now = Instant.now().getEpochSecond();
            var item = QueueItem.restore(session.getUID(), now - 60, session);
            var destinationLimits = new DestinationConcurrency(1, 5);
            try (var occupied = destinationLimits.tryAcquire(QueueItem.restore("occupied", now, session), now, 0).orElseThrow();
                 var terminal = destinationLimits.tryAcquire(item, now, 60).orElseThrow()) {
                result = new RelayDequeue(testQueue) {
                    @Override void attemptDelivery(RelaySession ignored) {
                        throw new AssertionError("Expired saturated destination must not connect");
                    }
                }.processClaimedItem(item, now);
                assertEquals(1, destinationLimits.activeDestinations());
            }
            assertEquals(QueueMutationType.DEAD, result.mutation().type());
            assertEquals(1, result.newItems().size());
            var bounce = result.newItems().getFirst().getSession().getEnvelopes().getFirst();
            assertEquals("", bounce.getMail());
            assertEquals(List.of("author@example.com"), bounce.getRcpts());
            String report = new String(bounce.readMessageBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(report.contains("Status: 5.4.7"));
            assertTrue(report.contains("Final-Recipient: RFC822; target@example.net"));
        } finally {
            if (previous == null) config.remove("queue"); else config.put("queue", previous);
            if (result != null) {
                for (RelaySession bounce : result.newItems()) {
                    for (MessageEnvelope envelope : bounce.getSession().getEnvelopes()) {
                        if (envelope.getFile() != null) Files.deleteIfExists(Path.of(envelope.getFile()));
                    }
                }
            }
        }
    }

    @Test
    void countExhaustionIsDeadInsteadOfAnImmediateRescheduleAndFutureCreationIsNotExpired() {
        var config = Config.getServer().getMap();
        Object previous = config.put("queue", java.util.Map.of("retry",
                java.util.Map.of("totalRetries", 0L, "maxAgeSeconds", 60L)));
        try {
            RelaySession session = relaySessionWithEnvelope("count-exhausted", List.of("target@example.net"));
            session.getSession().getEnvelopes().getFirst().setMail("");
            long now = Instant.now().getEpochSecond();
            var item = QueueItem.restore(session.getUID(), now + 10, session);
            var dequeue = new TestRelayDequeue(testQueue, attempted ->
                    attempted.getSession().getSessionTransactionList().addTransaction("CONNECT", "451 Try later", true));
            assertEquals(QueueMutationType.DEAD, dequeue.processClaimedItem(item, now).mutation().type());
            assertEquals(QueueMutationType.DEAD, dequeue.retrySession(item, session, now, List.of()).mutation().type());
            assertEquals(0, session.getRetryCount());
        } finally {
            if (previous == null) config.remove("queue"); else config.put("queue", previous);
        }
    }

    @Test
    void aSuspendedAttemptIsCountedLikeAFailedOneWithoutBeingTried() {
        String reason = "451 4.4.1 Destination not responding: 101 Read timed out";
        var dequeue = new TestRelayDequeue(testQueue, attempted -> {
            throw new AssertionError("A suspended attempt must not be tried");
        });
        RelaySession session = relaySessionWithEnvelope("suspended", List.of("tony@example.com"));
        testQueue.enqueue(session);
        long now = Instant.now().getEpochSecond();

        QueueItem<RelaySession> claimed = claimSingle(session.getUID());
        RelayQueueWorkResult result = dequeue.suspendClaimedItem(claimed, now, reason);

        assertEquals(QueueMutationType.RESCHEDULE, result.mutation().type());
        assertEquals(reason, result.mutation().lastError());
        assertEquals(1, claimed.getRetryCount());
        assertEquals(1, claimed.getPayload().getRetryCount());
        assertTrue(result.mutation().nextAttemptAtEpochSeconds() > now);
        assertEquals(0, dequeue.generatedBounceCount);
    }

    @Test
    void anAttemptThatEndsBeforeItsFirstEnvelopeIsNotLoggedAsAnError() {
        String reason = "451 4.4.1 Destination not responding: 101 Read timed out";
        var refused = new TestRelayDequeue(testQueue, attempted -> attempted.getSession().getSessionTransactionList()
                .addTransaction("SMTP", "101 Connection refused", true));

        List<String> errors = errorsLogged(() -> {
            RelaySession first = relaySessionWithEnvelope("refused", List.of("tony@example.com"));
            long now = Instant.now().getEpochSecond();
            refused.processClaimedItem(QueueItem.restore(first.getUID(), now, first), now);
            RelaySession second = relaySessionWithEnvelope("suspended-quiet", List.of("tony@example.com"));
            refused.suspendClaimedItem(QueueItem.restore(second.getUID(), now, second), now, reason);
        });

        assertEquals(List.of(), errors);
    }

    @Test
    void anAttemptMissingSomeEnvelopeTransactionsIsLoggedAsAnError() {
        RelaySession relay = relaySessionWithEnvelope("short", List.of("tony@example.com"));
        relay.getSession().addEnvelope(new MessageEnvelope().setRcpts(new ArrayList<>(List.of("pepper@example.com"))));
        EnvelopeTransactionList delivered = new EnvelopeTransactionList();
        delivered.addTransaction("DATA", "250 Delivered");
        relay.getSession().getSessionTransactionList().addEnvelope(delivered);

        List<String> errors = errorsLogged(() -> relayDequeue.processDeliveryResults(relay));

        assertEquals(1, errors.size());
        assertTrue(errors.getFirst().startsWith("Transaction/envelope size mismatch: txCount=1, envCount=2"));
    }

    @Test
    void aSuspendedAttemptThatUsesTheLastRetryBouncesWithTheDestinationsError() {
        var config = Config.getServer().getMap();
        Object previous = config.put("queue", java.util.Map.of("retry", java.util.Map.of("totalRetries", 0L)));
        try {
            String reason = "451 4.4.1 Destination not responding: 101 Read timed out";
            var dequeue = new TestRelayDequeue(testQueue, attempted -> {
                throw new AssertionError("A suspended attempt must not be tried");
            });
            RelaySession session = relaySessionWithEnvelope("suspended-last", List.of("tony@example.com"));
            var item = QueueItem.restore(session.getUID(), Instant.now().getEpochSecond(), session);

            RelayQueueWorkResult result = dequeue.suspendClaimedItem(item, Instant.now().getEpochSecond(), reason);

            assertEquals(QueueMutationType.DEAD, result.mutation().type());
            assertEquals(reason, result.mutation().lastError());
            assertEquals(1, dequeue.generatedBounceCount);
        } finally {
            if (previous == null) config.remove("queue"); else config.put("queue", previous);
        }
    }

    @Test
    void aMessageWhoseFileIsMissingIsCountedLikeAFailedAttemptWithoutBeingTried() throws Exception {
        List<RelaySession> attempted = new ArrayList<>();
        var dequeue = new TestRelayDequeue(testQueue, attempted::add);
        Path file = Files.writeString(tempDir.resolve("missing.eml"), "Subject: test\r\n\r\nBody\r\n");
        RelaySession queued = relaySessionWithEnvelope("missing-file", List.of("tony@example.com"));
        queued.getSession().getEnvelopes().getFirst().setFile(file.toString());
        // As the queue stores it, read on a host that does not have its file.
        RelaySession session = (RelaySession) QueuePayloadCodec.deserialize(QueuePayloadCodec.serialize(queued));
        Files.delete(file);
        long now = Instant.now().getEpochSecond();
        var item = QueueItem.restore(session.getUID(), now, session);

        RelayQueueWorkResult result = dequeue.processClaimedItem(item, now);

        assertEquals(List.of(), attempted);
        assertEquals(QueueMutationType.RESCHEDULE, result.mutation().type());
        assertEquals("451 4.3.0 Message file is missing", result.mutation().lastError());
        assertEquals(1, item.getRetryCount());
        assertTrue(result.mutation().nextAttemptAtEpochSeconds() > now);
        assertTrue(result.cleanupPaths().isEmpty());

        Files.writeString(file, "Subject: test\r\n\r\nBody\r\n");
        dequeue.processClaimedItem(item, now);

        assertEquals(1, attempted.size(), "Tried once its file is back");
    }

    @Test
    void aSessionWithAMessageWhoseFileIsThereIsTried() throws Exception {
        List<RelaySession> attempted = new ArrayList<>();
        var dequeue = new TestRelayDequeue(testQueue, attempted::add);
        Path file = Files.writeString(tempDir.resolve("present.eml"), "Subject: test\r\n\r\nBody\r\n");
        RelaySession session = relaySessionWithEnvelope("one-missing-file", List.of("tony@example.com"));
        session.getSession().getEnvelopes().getFirst().setFile(tempDir.resolve("gone.eml").toString());
        session.getSession().addEnvelope(new MessageEnvelope().setRcpts(new ArrayList<>(List.of("pepper@example.com")))
                .setFile(file.toString()));
        long now = Instant.now().getEpochSecond();

        dequeue.processClaimedItem(QueueItem.restore(session.getUID(), now, session), now);

        assertEquals(1, attempted.size());
    }

    @Test
    void nextRetryNeverOvershootsMaximumQueueAge() {
        var retry = Config.getServer().getMap();
        Object previous = retry.put("queue", java.util.Map.of("retry", java.util.Map.of("maxAgeSeconds", 432000L)));
        try {
            RelaySession session = relaySessionWithEnvelope("near-expiry", List.of("tony@example.com"));
            long now = Instant.now().getEpochSecond();
            QueueItem<RelaySession> item = QueueItem.restore(session.getUID(), now - 431990, session);
            RelayQueueWorkResult result = relayDequeue.retrySession(item, session, now, List.of());
            assertEquals(now + 10, result.mutation().nextAttemptAtEpochSeconds());
        } finally {
            if (previous == null) retry.remove("queue"); else retry.put("queue", previous);
        }
    }

    @Test
    void testCountRecipientsSingleEnvelope() {
        Session session = createTestSession();
        RelaySession relaySession = new RelaySession(session);

        MessageEnvelope envelope = new MessageEnvelope();
        envelope.setRcpts(List.of("tony@example.com", "pepper@example.com", "happy@example.com"));
        session.addEnvelope(envelope);

        assertEquals(3, relayDequeue.countRecipients(relaySession));
    }

    @Test
    void testCountRecipientsMultipleEnvelopes() {
        Session session = createTestSession();
        RelaySession relaySession = new RelaySession(session);

        MessageEnvelope envelope1 = new MessageEnvelope();
        envelope1.setRcpts(List.of("tony@example.com", "pepper@example.com"));
        session.addEnvelope(envelope1);

        MessageEnvelope envelope2 = new MessageEnvelope();
        envelope2.setRcpts(List.of("happy@example.com"));
        session.addEnvelope(envelope2);

        assertEquals(3, relayDequeue.countRecipients(relaySession));
    }

    @Test
    void testCountRecipientsEmptyEnvelopes() {
        assertEquals(0, relayDequeue.countRecipients(new RelaySession(createTestSession())));
    }

    @Test
    void testCountRecipientsNullRecipients() {
        Session session = createTestSession();
        RelaySession relaySession = new RelaySession(session);

        MessageEnvelope envelope = new MessageEnvelope();
        envelope.setRcpts(null);
        session.addEnvelope(envelope);

        assertEquals(0, relayDequeue.countRecipients(relaySession));
    }

    @Test
    void testProcessDeliveryResultsAllSuccessful() {
        Session session = createTestSession();
        RelaySession relaySession = new RelaySession(session);

        MessageEnvelope envelope = new MessageEnvelope();
        envelope.setRcpts(List.of("tony@example.com"));
        session.addEnvelope(envelope);

        SessionTransactionList txList = session.getSessionTransactionList();
        EnvelopeTransactionList delivered = new EnvelopeTransactionList();
        delivered.addTransaction("DATA", "250 Delivered");
        txList.getEnvelopes().add(delivered);

        RelayDeliveryResult result = relayDequeue.processDeliveryResults(relaySession);

        assertEquals(1, result.getRemovedCount());
        assertEquals(0, result.getRemainingCount());
    }

    @Test
    void testProcessDeliveryResultsAllFailed() {
        Session session = createTestSession();
        RelaySession relaySession = new RelaySession(session);

        MessageEnvelope envelope = new MessageEnvelope();
        envelope.setRcpts(new ArrayList<>(List.of("tony@example.com", "pepper@example.com")));
        session.addEnvelope(envelope);

        EnvelopeTransactionList envTxList = new EnvelopeTransactionList();
        envTxList.addTransaction("RCPT", "RCPT TO:<tony@example.com>", "550 Mailbox unavailable", true);
        envTxList.addTransaction("RCPT", "RCPT TO:<pepper@example.com>", "550 Mailbox unavailable", true);
        session.getSessionTransactionList().getEnvelopes().add(envTxList);

        RelayDeliveryResult result = relayDequeue.processDeliveryResults(relaySession);

        assertEquals(0, result.getRemovedCount());
        assertEquals(1, result.getRemainingCount());
    }

    @Test
    void testProcessDeliveryResultsPartialSuccess() {
        Session session = createTestSession();
        RelaySession relaySession = new RelaySession(session);

        MessageEnvelope envelope = new MessageEnvelope();
        envelope.setRcpts(new ArrayList<>(List.of("tony@example.com", "pepper@example.com")));
        session.addEnvelope(envelope);

        EnvelopeTransactionList envTxList = new EnvelopeTransactionList();
        envTxList.addTransaction("RCPT", "RCPT TO:<tony@example.com>", "550 Mailbox unavailable", true);
        envTxList.addTransaction("RCPT", "RCPT TO:<pepper@example.com>", "250 OK");
        envTxList.addTransaction("DATA", "250 Delivered");
        session.getSessionTransactionList().getEnvelopes().add(envTxList);

        RelayDeliveryResult result = relayDequeue.processDeliveryResults(relaySession);

        assertEquals(0, result.getRemovedCount());
        assertEquals(1, result.getRemainingCount());
        assertEquals(1, envelope.getRcpts().size());
        assertTrue(envelope.getRcpts().contains("tony@example.com"));
    }

    @Test
    void testCleanupSuccessfulEnvelopesDeletesFiles() throws Exception {
        File tempFile = tempDir.resolve("test-envelope.eml").toFile();
        Files.writeString(tempFile.toPath(), "test content");

        MessageEnvelope envelope = new MessageEnvelope();
        envelope.setFile(tempFile.getAbsolutePath());

        relayDequeue.cleanupSuccessfulEnvelopes(List.of(envelope));

        assertFalse(Files.exists(tempFile.toPath()));
    }

    @Test
    void missingFinalDataConfirmationNeverAcknowledgesMailOrDropsAcceptedRecipients() {
        RelaySession relay = relaySessionWithEnvelope("interrupted", List.of("one@example.test", "two@example.test"));
        EnvelopeTransactionList transactions = new EnvelopeTransactionList();
        transactions.addTransaction("MAIL", "250 OK");
        transactions.addTransaction("RCPT", "RCPT TO:<one@example.test>", "250 OK");
        transactions.addTransaction("RCPT", "RCPT TO:<two@example.test>", "451 Try later", true);
        relay.getSession().getSessionTransactionList().addEnvelope(transactions);

        assertEquals(0, relayDequeue.processDeliveryResults(relay).getRemovedCount());
        assertEquals(List.of("one@example.test", "two@example.test"),
                relay.getSession().getEnvelopes().getFirst().getRcpts());
    }

    @Test
    void dataFailureRetainsRecipientsWhoseRcptWasAccepted() {
        RelaySession relay = relaySessionWithEnvelope("data-failed", List.of("one@example.test", "two@example.test"));
        EnvelopeTransactionList transactions = new EnvelopeTransactionList();
        transactions.addTransaction("RCPT", "RCPT TO:<one@example.test>", "250 OK");
        transactions.addTransaction("RCPT", "RCPT TO:<two@example.test>", "451 Try later", true);
        transactions.addTransaction("DATA", "451 Storage unavailable", true);
        relay.getSession().getSessionTransactionList().addEnvelope(transactions);

        assertEquals(0, relayDequeue.processDeliveryResults(relay).getRemovedCount());
        assertEquals(2, relay.getSession().getEnvelopes().getFirst().getRcpts().size());
    }

    @Test
    void testCleanupSuccessfulEnvelopesHandlesNonExistentFiles() {
        MessageEnvelope envelope = new MessageEnvelope();
        envelope.setFile("/nonexistent/file.eml");

        assertDoesNotThrow(() -> relayDequeue.cleanupSuccessfulEnvelopes(List.of(envelope)));
    }

    @Test
    void testCleanupSuccessfulEnvelopesHandlesNullFile() {
        MessageEnvelope envelope = new MessageEnvelope();
        envelope.setFile(null);

        assertDoesNotThrow(() -> relayDequeue.cleanupSuccessfulEnvelopes(List.of(envelope)));
    }

    @Test
    void testDeliveryResultGettersWork() {
        List<MessageEnvelope> envelopes = new ArrayList<>();
        RelayDeliveryResult result = new RelayDeliveryResult(3, 2, envelopes);

        assertEquals(3, result.getRemovedCount());
        assertEquals(2, result.getRemainingCount());
        assertSame(envelopes, result.getSuccessfulEnvelopes());
    }

    @Test
    void testBumpRetryCountUpdatesLastRetryTime() {
        Session session = createTestSession();
        RelaySession relaySession = new RelaySession(session);

        long initialRetryTime = relaySession.getLastRetryTime();
        relaySession.bumpRetryCount();

        assertTrue(relaySession.getLastRetryTime() >= initialRetryTime);
        assertEquals(1, relaySession.getRetryCount());
    }

    private QueueItem<RelaySession> claimSingle(String uid) {
        long now = Instant.now().getEpochSecond();
        QueueItem<RelaySession> claimed = testQueue.claimReady(1, now, "test", now + 300).getFirst();
        assertEquals(uid, claimed.getUid());
        return claimed;
    }

    private RelaySession relaySessionWithEnvelope(String sessionUid, List<String> recipients) {
        Session session = new Session().setUID(sessionUid);
        MessageEnvelope envelope = new MessageEnvelope();
        envelope.setRcpts(new ArrayList<>(recipients));
        session.addEnvelope(envelope);
        return new RelaySession(session);
    }

    private static List<String> errorsLogged(Runnable action) {
        Logger logger = (Logger) LogManager.getLogger(RelayDequeue.class);
        List<String> errors = new ArrayList<>();
        AbstractAppender appender = new AbstractAppender("relay-dequeue-test", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                if (event.getLevel().isMoreSpecificThan(Level.ERROR)) {
                    errors.add(event.getMessage().getFormattedMessage());
                }
            }
        };
        Level previousLevel = logger.getLevel();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.ERROR);
        try {
            action.run();
        } finally {
            logger.removeAppender(appender);
            logger.setLevel(previousLevel);
            appender.stop();
        }
        return errors;
    }

    private Session createTestSession() {
        return new Session().setUID("test-uid-" + System.nanoTime());
    }

    private static class TestRelayDequeue extends RelayDequeue {
        private final Consumer<RelaySession> deliveryScript;
        private int generatedBounceCount;

        private TestRelayDequeue(PersistentQueue<RelaySession> queue, Consumer<RelaySession> deliveryScript) {
            super(queue);
            this.deliveryScript = deliveryScript;
        }

        @Override
        void attemptDelivery(RelaySession relaySession) {
            if (deliveryScript != null) {
                deliveryScript.accept(relaySession);
            }
        }

        @Override
        PreparedNotifications generateBounces(RelaySession relaySession) {
            generatedBounceCount += countRecipients(relaySession);
            return new PreparedNotifications(List.of(), List.of());
        }
    }

    private static class TestPooledLmtpDelivery extends PooledLmtpDelivery {
        private int invocations;

        @Override
        public boolean deliver(Session sourceSession, long maxAttempts, int retryDelaySeconds) {
            invocations++;
            sourceSession.getSessionTransactionList().clear();
            sourceSession.getSessionTransactionList().addEnvelope(new EnvelopeTransactionList());
            return true;
        }
    }
}
