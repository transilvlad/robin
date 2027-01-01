package com.mimecast.robin.queue;

import com.mimecast.robin.main.Config;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.session.EmailDirection;
import com.mimecast.robin.smtp.session.Session;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
@Execution(ExecutionMode.SAME_THREAD)
class S3RelayDequeueTest {
    private static final String MESSAGE = "From: sender@example.com\r\nTo: user01@example.com\r\nSubject: Test\r\n\r\nBody\r\n";

    @TempDir
    Path tempDir;

    private PersistentQueue<RelaySession> queue;
    private MockWebServer server;
    private Map<String, Object> s3;
    private Object previous;

    @BeforeEach
    void setUp() throws IOException {
        queue = PersistentQueue.getInstance();
        queue.clear();
        server = new MockWebServer();
        server.start();
        s3 = new HashMap<>();
        s3.put("enabled", true);
        s3.put("endpoint", server.url("/").toString());
        s3.put("bucket", "mail");
        s3.put("accessKey", "robin");
        s3.put("secretKey", "secret");
        previous = Config.getServer().getMap().put("s3", s3);
    }

    @AfterEach
    void tearDown() throws IOException {
        queue.clear();
        queue.close();
        if (previous == null) Config.getServer().getMap().remove("s3"); else Config.getServer().getMap().put("s3", previous);
        server.close();
    }

    @Test
    void aQueuedMessageIsStoredUnderItsKeyAndLeavesTheQueue() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200));
        RelaySession relaySession = session("copies/2026/12/31/uid-1.eml");

        RelayQueueWorkResult result = process(relaySession);

        RecordedRequest request = server.takeRequest(2, TimeUnit.SECONDS);
        assertNotNull(request);
        assertEquals("/mail/copies/2026/12/31/uid-1.eml", request.getPath());
        assertEquals(MESSAGE, request.getBody().readUtf8());
        assertEquals("user01@example.com", request.getHeader("x-amz-meta-rcpt-to"));
        assertEquals("inbound", request.getHeader("x-amz-meta-direction"));
        assertEquals(QueueMutationType.ACK, result.mutation().type());
        assertEquals(1, result.cleanupPaths().size());
        assertEquals(0, queue.size());
    }

    @Test
    void aMessageTheStoreDidNotTakeIsTriedAgainLater() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(503));
        RelaySession relaySession = session("copies/uid-1.eml");

        RelayQueueWorkResult result = process(relaySession);

        assertEquals(QueueMutationType.RESCHEDULE, result.mutation().type());
        assertEquals("451 4.3.0 S3 storage failed: HTTP 503", result.mutation().lastError());
        assertEquals(1, queue.getByUID(relaySession.getUID()).getRetryCount());
        assertEquals(1, queue.size());
        assertTrue(result.newItems().isEmpty());
        assertTrue(result.cleanupPaths().isEmpty());
    }

    @Test
    void aMessageOutOfRetriesIsGivenUpWithoutANotificationUnlessBounceIsSet() throws Exception {
        s3.put("maxRetryCount", 0L);
        server.enqueue(new MockResponse().setResponseCode(503));
        server.enqueue(new MockResponse().setResponseCode(503));

        RelayQueueWorkResult silent = process(session("copies/uid-1.eml"));
        assertEquals(QueueMutationType.DEAD, silent.mutation().type());
        assertTrue(silent.newItems().isEmpty());

        s3.put("bounce", true);
        RelayQueueWorkResult notified = process(session("copies/uid-2.eml"));
        try {
            assertEquals(QueueMutationType.DEAD, notified.mutation().type());
            assertEquals(1, notified.newItems().size());
            MessageEnvelope bounce = notified.newItems().getFirst().getSession().getEnvelopes().getFirst();
            assertEquals(List.of("sender@example.com"), bounce.getRcpts());
        } finally {
            for (RelaySession bounce : notified.newItems()) {
                for (MessageEnvelope envelope : bounce.getSession().getEnvelopes()) {
                    if (envelope.getFile() != null) Files.deleteIfExists(Path.of(envelope.getFile()));
                }
            }
        }
    }

    @Test
    void theBounceSettingOfS3DecidesAloneWhetherTheSenderIsNotified() throws Exception {
        var config = Config.getServer().getMap();
        Object relay = config.put("relay", new HashMap<>(Map.of("bounce", false)));
        s3.put("maxRetryCount", 0L);
        s3.put("bounce", true);
        server.enqueue(new MockResponse().setResponseCode(503));
        List<RelaySession> notifications = new ArrayList<>();
        try {
            RelayQueueWorkResult notified = process(session("copies/uid-1.eml"));
            notifications.addAll(notified.newItems());

            assertEquals(QueueMutationType.DEAD, notified.mutation().type());
            assertEquals(1, notified.newItems().size(), "The relay's bounce: false is for mail it delivers");
        } finally {
            if (relay == null) config.remove("relay"); else config.put("relay", relay);
            deleteFiles(notifications);
        }
    }

    @Test
    void anAdministratorBounceNotifiesAsTheBounceSettingOfS3Says() throws Exception {
        List<RelaySession> notifications = new ArrayList<>();
        try {
            // The relay notifies by default, which is not for a copy its recipients may have got.
            RelaySession silent = session("copies/uid-1.eml");
            RelayQueueWorkResult result = new RelayDequeue(queue).bounceClaimedItem(QueueItem.ready(silent),
                    "554 5.7.1 Bounced by administrator");
            notifications.addAll(result.newItems());
            assertEquals(QueueMutationType.DEAD, result.mutation().type());
            assertTrue(result.newItems().isEmpty());

            s3.put("bounce", true);
            result = new RelayDequeue(queue).bounceClaimedItem(QueueItem.ready(session("copies/uid-2.eml")),
                    "554 5.7.1 Bounced by administrator");
            notifications.addAll(result.newItems());
            assertEquals(QueueMutationType.DEAD, result.mutation().type());
            assertEquals(1, result.newItems().size());
            assertEquals(List.of("sender@example.com"),
                    result.newItems().getFirst().getSession().getEnvelopes().getFirst().getRcpts());
        } finally {
            deleteFiles(notifications);
        }
    }

    private static void deleteFiles(List<RelaySession> notifications) throws IOException {
        for (RelaySession notification : notifications) {
            for (MessageEnvelope envelope : notification.getSession().getEnvelopes()) {
                if (envelope.getFile() != null) Files.deleteIfExists(Path.of(envelope.getFile()));
            }
        }
    }

    @Test
    void aMessageTooOldToRetryIsGivenUpWithoutANotificationUnlessBounceIsSet() throws Exception {
        var config = Config.getServer().getMap();
        Object queueSettings = config.put("queue", Map.of("retry", Map.of("maxAgeSeconds", 60L)));
        try {
            long now = Instant.now().getEpochSecond();
            RelaySession relaySession = session("copies/uid-1.eml");

            RelayQueueWorkResult expired = new RelayDequeue(queue)
                    .processClaimedItem(QueueItem.restore(relaySession.getUID(), now - 60, relaySession), now);

            assertEquals(QueueMutationType.DEAD, expired.mutation().type());
            assertEquals("554 5.4.7 Delivery time expired", expired.mutation().lastError());
            assertTrue(expired.newItems().isEmpty());
            assertEquals(0, server.getRequestCount());
        } finally {
            if (queueSettings == null) config.remove("queue"); else config.put("queue", queueSettings);
        }
    }

    @Test
    void theRetryCountComesFromTheS3Settings() {
        assertEquals(30, new RelaySession(new Session()).setProtocol("s3").getMaxRetryCount());
        s3.put("maxRetryCount", 5L);
        assertEquals(5, new RelaySession(new Session()).setProtocol("S3").getMaxRetryCount());
    }

    private RelaySession session(String key) throws IOException {
        RelaySession relaySession = new RelaySession(new Session().setUID("s3-queue-" + System.nanoTime()));
        relaySession.setProtocol("s3").setMailbox(key);
        relaySession.getSession().setDirection(EmailDirection.INBOUND);
        Path file = Files.createTempFile(tempDir, "s3-queue-", ".eml");
        Files.writeString(file, MESSAGE);
        MessageEnvelope envelope = new MessageEnvelope()
                .setMail("sender@example.com")
                .setRcpts(new ArrayList<>(List.of("user01@example.com")));
        envelope.setFile(file.toString());
        relaySession.getSession().addEnvelope(envelope);
        return relaySession;
    }

    private RelayQueueWorkResult process(RelaySession relaySession) {
        queue.enqueue(relaySession);
        long now = Instant.now().getEpochSecond();
        QueueItem<RelaySession> claimed = queue.claimReady(1, now, "test", now + 60).getFirst();
        RelayQueueWorkResult result = new RelayDequeue(queue).processClaimedItem(claimed, now);
        queue.applyMutations(new QueueMutationBatch<>(List.of(result.mutation()), List.of()));
        return result;
    }
}
