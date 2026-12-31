package com.mimecast.robin.storage;

import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Factories;
import com.mimecast.robin.main.Foundation;
import com.mimecast.robin.queue.InMemoryQueueDatabase;
import com.mimecast.robin.queue.PersistentQueue;
import com.mimecast.robin.queue.QueueItem;
import com.mimecast.robin.queue.QueueListFilter;
import com.mimecast.robin.queue.RelaySession;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.session.EmailDirection;
import com.mimecast.robin.smtp.session.Session;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;

import javax.naming.ConfigurationException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
@Execution(ExecutionMode.SAME_THREAD)
class S3StorageProcessorTest {
    private static final String MESSAGE = "From: sender@example.com\r\nTo: user@example.com\r\nSubject: Test\r\n\r\nBody\r\n";

    private PersistentQueue<RelaySession> queue;
    private MockWebServer server;
    private Map<String, Object> s3;
    private Object previous;
    private final List<Path> files = new ArrayList<>();

    @BeforeAll
    static void beforeAll() throws ConfigurationException {
        Foundation.init("src/test/resources/cfg/");
    }

    @BeforeEach
    void setUp() throws IOException {
        PersistentQueue.getInstance().close();
        Factories.setQueueDatabase(InMemoryQueueDatabase::new);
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
        s3.put("keyPrefix", "copies");
        s3.put("inlineSaveRetryDelay", 0L);
        previous = Config.getServer().getMap().put("s3", s3);
    }

    @AfterEach
    void tearDown() throws IOException {
        for (QueueItem<RelaySession> item : queue.list(0, 50, QueueListFilter.activeOnly()).items()) {
            for (MessageEnvelope envelope : item.getPayload().getSession().getEnvelopes()) {
                if (envelope.getFile() != null) files.add(Path.of(envelope.getFile()));
            }
        }
        for (Path file : files) {
            Files.deleteIfExists(file);
        }
        queue.clear();
        queue.close();
        Factories.setQueueDatabase(null);
        if (previous == null) Config.getServer().getMap().remove("s3"); else Config.getServer().getMap().put("s3", previous);
        server.close();
    }

    @Test
    void aDisabledStoreIsNotCalled() throws Exception {
        s3.put("enabled", false);
        s3.put("mode", "sync");

        assertTrue(new S3StorageProcessor().process(connection(EmailDirection.INBOUND), null));

        assertEquals(0, server.getRequestCount());
        assertEquals(0, queue.size());
    }

    @Test
    void asyncModeQueuesTheMessageUnderItsKeyWithoutCallingTheStore() throws Exception {
        Connection connection = connection(EmailDirection.INBOUND);

        assertTrue(new S3StorageProcessor().process(connection, null));

        assertEquals(0, server.getRequestCount());
        RelaySession queued = queue.list(0, 10, QueueListFilter.activeOnly()).items().getFirst().getPayload();
        assertEquals("s3", queued.getProtocol());
        assertEquals(30, queued.getMaxRetryCount());
        assertTrue(queued.getMailbox().matches("copies/\\d{4}/\\d{2}/\\d{2}/" + connection.getSession().getUID() + "-1\\.eml"),
                queued.getMailbox());
        assertEquals(EmailDirection.INBOUND, queued.getSession().getDirection());
        MessageEnvelope envelope = queued.getSession().getEnvelopes().getFirst();
        assertEquals("sender@example.com", envelope.getMail());
        assertEquals(List.of("user01@example.com", "user02@example.com"), envelope.getRcpts());
    }

    @Test
    void syncModeStoresTheMessageWithItsEnvelopeWhileTheClientWaits() throws Exception {
        s3.put("mode", "sync");
        server.enqueue(new MockResponse().setResponseCode(200));
        Connection connection = connection(EmailDirection.OUTBOUND);

        assertTrue(new S3StorageProcessor().process(connection, null));

        assertEquals(0, queue.size());
        RecordedRequest request = server.takeRequest(2, TimeUnit.SECONDS);
        assertNotNull(request);
        assertTrue(request.getPath().matches("/mail/copies/\\d{4}/\\d{2}/\\d{2}/" + connection.getSession().getUID() + "-1\\.eml"),
                request.getPath());
        assertEquals(MESSAGE, request.getBody().readUtf8());
        assertEquals("sender@example.com", request.getHeader("x-amz-meta-mail-from"));
        assertEquals("user01@example.com,user02@example.com", request.getHeader("x-amz-meta-rcpt-to"));
        assertEquals("2", request.getHeader("x-amz-meta-rcpt-count"));
        assertEquals("outbound", request.getHeader("x-amz-meta-direction"));
    }

    @Test
    void syncModeTriesAgainAndThenQueuesTheMessage() throws Exception {
        s3.put("mode", "sync");
        s3.put("maxRetryCount", 7L);
        server.enqueue(new MockResponse().setResponseCode(503));
        server.enqueue(new MockResponse().setResponseCode(503));

        assertTrue(new S3StorageProcessor().process(connection(EmailDirection.INBOUND), null));

        assertEquals(2, server.getRequestCount());
        RelaySession queued = queue.list(0, 10, QueueListFilter.activeOnly()).items().getFirst().getPayload();
        assertEquals("s3", queued.getProtocol());
        assertEquals(7, queued.getMaxRetryCount());
        assertEquals(server.takeRequest().getPath(), "/mail/" + queued.getMailbox());
    }

    @Test
    void syncModeStopsTryingOnceTheMessageIsStored() throws Exception {
        s3.put("mode", "sync");
        s3.put("inlineSaveMaxAttempts", 3L);
        server.enqueue(new MockResponse().setResponseCode(500));
        server.enqueue(new MockResponse().setResponseCode(200));

        assertTrue(new S3StorageProcessor().process(connection(EmailDirection.INBOUND), null));

        assertEquals(2, server.getRequestCount());
        assertEquals(0, queue.size());
    }

    @Test
    void syncModeNotifiesTheSenderWhenSetToBounce() throws Exception {
        s3.put("mode", "sync");
        s3.put("inlineSaveMaxAttempts", 1L);
        s3.put("failureBehaviour", "bounce");
        server.enqueue(new MockResponse().setResponseCode(403).setBody("<Error><Code>AccessDenied</Code></Error>"));

        assertTrue(new S3StorageProcessor().process(connection(EmailDirection.INBOUND), null));

        List<QueueItem<RelaySession>> items = queue.list(0, 10, QueueListFilter.activeOnly()).items();
        assertEquals(1, items.size());
        RelaySession bounce = items.getFirst().getPayload();
        assertNotEquals("s3", bounce.getProtocol());
        MessageEnvelope envelope = bounce.getSession().getEnvelopes().getFirst();
        assertEquals("", envelope.getMail());
        assertEquals(List.of("sender@example.com"), envelope.getRcpts());
        String report = new String(envelope.readMessageBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(report.contains("S3 storage failed: HTTP 403 AccessDenied"), report);
        assertTrue(report.contains("user01@example.com") && report.contains("user02@example.com"), report);
    }

    @Test
    void syncModeQueuesAMessageWhoseRequestCouldNotBeBuilt() throws Exception {
        s3.put("mode", "sync");
        S3Delivery broken = new S3Delivery() {
            @Override
            public void store(MessageEnvelope envelope, String key, EmailDirection direction) {
                throw new IllegalArgumentException("Unexpected char in header value");
            }
        };

        assertTrue(new S3StorageProcessor(broken).process(connection(EmailDirection.INBOUND), null));

        assertEquals("s3", queue.list(0, 10, QueueListFilter.activeOnly()).items().getFirst().getPayload().getProtocol());
    }

    @Test
    void aMessageHeldInMemoryIsStoredAndQueuedLikeOneOnDisk() throws Exception {
        Connection connection = connection(EmailDirection.INBOUND);
        MessageEnvelope envelope = connection.getSession().getEnvelopes().getLast();
        envelope.setFile(null).setBytes(MESSAGE.getBytes(java.nio.charset.StandardCharsets.UTF_8));

        s3.put("mode", "sync");
        server.enqueue(new MockResponse().setResponseCode(200));
        assertTrue(new S3StorageProcessor().process(connection, null));
        assertEquals(MESSAGE, server.takeRequest(2, TimeUnit.SECONDS).getBody().readUtf8());

        s3.put("mode", "async");
        assertTrue(new S3StorageProcessor().process(connection, null));
        MessageEnvelope queued = queue.list(0, 10, QueueListFilter.activeOnly()).items().getFirst().getPayload()
                .getSession().getEnvelopes().getFirst();
        assertEquals(MESSAGE, Files.readString(Path.of(queued.getFile())));
    }

    @Test
    void aDirectionTurnedOffIsNotStored() throws Exception {
        s3.put("outbound", false);

        assertTrue(new S3StorageProcessor().process(connection(EmailDirection.OUTBOUND), null));
        assertEquals(0, queue.size());

        assertTrue(new S3StorageProcessor().process(connection(EmailDirection.INBOUND), null));
        assertEquals(1, queue.size());
    }

    @Test
    void envelopeMetadataIsEncodedCountedAndCutShort() {
        MessageEnvelope envelope = new MessageEnvelope().setMail("jos\u00e9 x@example.com");
        List<String> recipients = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            recipients.add("recipient-number-" + i + "@example.com");
        }
        envelope.setRcpts(recipients);

        Map<String, String> metadata = S3Delivery.metadata(envelope, EmailDirection.INBOUND);

        assertEquals("jos%C3%A9%20x@example.com", metadata.get("mail-from"));
        assertEquals("100", metadata.get("rcpt-count"));
        assertTrue(metadata.get("rcpt-to").length() <= 1024);
        assertEquals(Integer.parseInt(metadata.get("rcpt-listed")), metadata.get("rcpt-to").split(",").length);
        assertEquals("a%25b%2Cc", S3Delivery.encode("a%b,c"));
        assertFalse(S3Delivery.metadata(new MessageEnvelope().setMail("").setRcpts(new ArrayList<>(List.of("a@b.c"))), null)
                .containsKey("mail-from"));
    }

    private Connection connection(EmailDirection direction) throws IOException {
        Session session = new Session();
        session.setUID("s3-test-" + System.nanoTime());
        session.setDirection(direction);
        MessageEnvelope envelope = new MessageEnvelope()
                .setMail("sender@example.com")
                .setRcpts(new ArrayList<>(List.of("user01@example.com", "user02@example.com")));
        Path file = Files.createTempFile("s3-storage-", ".eml");
        Files.writeString(file, MESSAGE);
        files.add(file);
        envelope.setFile(file.toString());
        session.addEnvelope(envelope);
        return new Connection(session);
    }
}
