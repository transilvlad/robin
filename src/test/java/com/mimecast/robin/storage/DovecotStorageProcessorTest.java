package com.mimecast.robin.storage;

import com.mimecast.robin.config.BasicConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Factories;
import com.mimecast.robin.main.Foundation;
import com.mimecast.robin.queue.InMemoryQueueDatabase;
import com.mimecast.robin.queue.PersistentQueue;
import com.mimecast.robin.queue.QueueItem;
import com.mimecast.robin.queue.QueueListFilter;
import com.mimecast.robin.queue.QueueUnavailableException;
import com.mimecast.robin.queue.RelaySession;
import com.mimecast.robin.queue.relay.RelayMessage;
import com.mimecast.robin.sasl.SqlUserLookup;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.RefCountedFileMessageSource;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.session.EmailDirection;
import com.mimecast.robin.smtp.session.Session;
import com.mimecast.robin.smtp.transaction.EnvelopeTransactionList;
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
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Isolated
@Execution(ExecutionMode.SAME_THREAD)
class DovecotStorageProcessorTest {

    private PersistentQueue<RelaySession> queue;

    @BeforeAll
    static void beforeAll() throws ConfigurationException {
        Foundation.init("src/test/resources/cfg/");
    }

    @BeforeEach
    void setUp() {
        PersistentQueue<RelaySession> existing = PersistentQueue.getInstance();
        existing.close();
        Factories.setQueueDatabase(InMemoryQueueDatabase::new);
        queue = PersistentQueue.getInstance();
        queue.clear();

        Config.getServer().getDovecot().getMap().put("failureBehaviour", "retry");
        Config.getServer().getDovecot().getMap().put("saveLmtp", new java.util.LinkedHashMap<>(java.util.Map.of(
                "enabled", false
        )));
        Config.getServer().getDovecot().getMap().put("saveLda", new java.util.LinkedHashMap<>(java.util.Map.of(
                "enabled", true,
                "inline", false,
                "ldaBinary", "/usr/lib/dovecot/dovecot-lda",
                "inboxFolder", "INBOX",
                "sentFolder", "Sent",
                "maxConcurrency", 32,
                "ldaTimeoutSeconds", 30
        )));
    }

    @AfterEach
    void tearDown() {
        if (queue != null) {
            queue.clear();
            queue.close();
        }
        Factories.setQueueDatabase(null);
    }

    @Test
    void queuedLdaModeEnqueuesPrimaryDelivery() throws Exception {
        DovecotStorageProcessor processor = new DovecotStorageProcessor();
        Connection connection = createInboundConnection(List.of("user01@example.com", "user02@example.com"));

        boolean result = processor.process(connection, null);
        QueueItem<RelaySession> queued = queue.list(0, 10, QueueListFilter.activeOnly()).items().getFirst();

        assertTrue(result);
        assertEquals(1, queue.size());
        assertEquals("dovecot-lda", queued.getProtocol());
        assertEquals("INBOX", queued.getPayload().getMailbox());
        assertEquals(List.of("user01@example.com", "user02@example.com"),
                queued.getPayload().getSession().getEnvelopes().getFirst().getRcpts());
    }

    @Test
    void lmtpDisabledNeverQueuesLmtpProtocol() throws Exception {
        // Explicitly disable LMTP, enable LDA
        Config.getServer().getDovecot().getMap().put("saveLmtp", new java.util.LinkedHashMap<>(java.util.Map.of(
                "enabled", false,
                "inline", false
        )));
        Config.getServer().getDovecot().getMap().put("saveLda", new java.util.LinkedHashMap<>(java.util.Map.of(
                "enabled", true,
                "inline", false,
                "ldaBinary", "/usr/lib/dovecot/dovecot-lda",
                "inboxFolder", "INBOX"
        )));

        DovecotStorageProcessor processor = new DovecotStorageProcessor();
        Connection connection = createInboundConnection(List.of("user@example.com"));

        processor.process(connection, null);

        // Verify no queue items have "lmtp" protocol
        List<QueueItem<RelaySession>> items = queue.list(0, 100, QueueListFilter.activeOnly()).items();
        for (QueueItem<RelaySession> item : items) {
            assertTrue(!item.getProtocol().equals("lmtp"),
                    "Found LMTP queue item when LMTP is disabled: " + item.getProtocol());
        }
    }

    @Test
    void lmtpEnabledQueuesLmtpProtocol() throws Exception {
        // Enable LMTP with queued (non-inline) mode
        Config.getServer().getDovecot().getMap().put("saveLmtp", new java.util.LinkedHashMap<>(java.util.Map.of(
                "enabled", true,
                "inline", false,
                "servers", List.of("localhost:24")
        )));
        Config.getServer().getDovecot().getMap().put("saveLda", new java.util.LinkedHashMap<>(java.util.Map.of(
                "enabled", false
        )));

        DovecotStorageProcessor processor = new DovecotStorageProcessor();
        Connection connection = createInboundConnection(List.of("user@example.com"));

        processor.process(connection, null);

        assertEquals(1, queue.size());
        QueueItem<RelaySession> queued = queue.list(0, 10, QueueListFilter.activeOnly()).items().getFirst();
        assertEquals("lmtp", queued.getProtocol());
    }

    @Test
    void lmtpDeliveryTheQueueCannotReachLeavesNoQueueFile() throws Exception {
        Config.getServer().getDovecot().getMap().put("saveLmtp", new java.util.LinkedHashMap<>(java.util.Map.of(
                "enabled", true,
                "inline", false,
                "servers", List.of("localhost:24")
        )));
        Config.getServer().getDovecot().getMap().put("saveLda", new java.util.LinkedHashMap<>(java.util.Map.of(
                "enabled", false
        )));
        queue.close();
        Factories.setQueueDatabase(() -> new InMemoryQueueDatabase<>() {
            @Override
            public synchronized QueueItem<RelaySession> enqueue(QueueItem<RelaySession> item) {
                throw new QueueUnavailableException("Failed to enqueue item", null);
            }
        });
        queue = PersistentQueue.getInstance();
        Set<Path> before = queueFiles();

        DovecotStorageProcessor processor = new DovecotStorageProcessor();
        Connection connection = createInboundConnection(List.of("user@example.com"));

        assertThrows(IOException.class, () -> processor.process(connection, null));
        assertEquals(0, queue.size());
        assertEquals(before, queueFiles(), "the queue file persisted for the delivery must be deleted");
    }

    private static Set<Path> queueFiles() throws IOException {
        Path queueDir = Path.of(Config.getServer().getStorage().getStringProperty("path", "/tmp/store"), "queue");
        if (!Files.isDirectory(queueDir)) {
            return Set.of();
        }
        try (Stream<Path> files = Files.list(queueDir)) {
            return files.collect(Collectors.toSet());
        }
    }

    @Test
    void bothBackendsDisabledQueuesNothing() throws Exception {
        Config.getServer().getDovecot().getMap().put("saveLmtp", new java.util.LinkedHashMap<>(java.util.Map.of(
                "enabled", false
        )));
        Config.getServer().getDovecot().getMap().put("saveLda", new java.util.LinkedHashMap<>(java.util.Map.of(
                "enabled", false
        )));

        DovecotStorageProcessor processor = new DovecotStorageProcessor();
        Connection connection = createInboundConnection(List.of("user@example.com"));

        processor.process(connection, null);

        assertEquals(0, queue.size());
    }

    @Test
    void inlineLmtpRetriesFailedAndUnknownRecipientsButNotConfirmedDelivery() throws Exception {
        Config.getServer().getDovecot().getMap().put("saveLmtp", java.util.Map.of("enabled", true, "inline", true));
        var connection = createInboundConnection(List.of("first@example.com", "failed@example.com", "unknown@example.com"));
        Path original = Path.of(connection.getSession().getEnvelopes().getFirst().getFile());
        var delivery = new PooledLmtpDelivery() {
            @Override public boolean deliver(Session session, long attempts, int delay) {
                var tx = new EnvelopeTransactionList();
                for (String recipient : session.getEnvelopes().getFirst().getRcpts()) {
                    tx.addTransaction("RCPT", "RCPT TO:<" + recipient + ">", "250 Admitted");
                }
                tx.addTransaction("LMTP", "RCPT TO:<first@example.com>", "250 Delivered");
                tx.addTransaction("LMTP", "RCPT TO:<failed@example.com>", "550 Missing", true);
                session.getSessionTransactionList().addEnvelope(tx);
                return false;
            }
        };
        try {
            new DovecotStorageProcessor(delivery).saveToLmtp(connection, null, Config.getServer());
            var queued = queue.list(0, 10, QueueListFilter.activeOnly()).items();
            var recipients = queued.stream().flatMap(item -> item.getPayload().getSession().getEnvelopes().getFirst()
                    .getRcpts().stream()).sorted().toList();
            assertEquals(List.of("failed@example.com", "unknown@example.com"), recipients);
            for (var item : queued) {
                assertTrue(new String(item.getPayload().getSession().getEnvelopes().getFirst().readMessageBytes(),
                        java.nio.charset.StandardCharsets.UTF_8).contains("Subject: Test"));
            }
        } finally {
            for (var item : queue.list(0, 10, QueueListFilter.activeOnly()).items()) {
                Files.deleteIfExists(Path.of(item.getPayload().getSession().getEnvelopes().getFirst().getFile()));
            }
            Files.deleteIfExists(original);
        }
    }

    @Test
    void chaosHeaderQueuesNamedRecipientAndDeliversOthers() throws Exception {
        Config.getServer().getDovecot().getMap().put("saveLmtp", java.util.Map.of("enabled", true, "inline", true));
        var connection = createInboundConnection(List.of("first@example.com", "chaos@example.com"));
        Path original = Path.of(connection.getSession().getEnvelopes().getFirst().getFile());
        List<String> delivered = new ArrayList<>();
        var delivery = new PooledLmtpDelivery() {
            @Override public boolean deliver(Session session, long attempts, int delay) {
                delivered.addAll(session.getEnvelopes().getFirst().getRcpts());
                var tx = new EnvelopeTransactionList();
                for (String recipient : session.getEnvelopes().getFirst().getRcpts()) {
                    tx.addTransaction("LMTP", "RCPT TO:<" + recipient + ">", "250 Delivered");
                }
                session.getSessionTransactionList().addEnvelope(tx);
                return true;
            }
        };
        var parser = new com.mimecast.robin.mime.EmailParser(new com.mimecast.robin.smtp.io.LineInputStream(
                new java.io.ByteArrayInputStream(("X-Robin-Chaos: DovecotLmtp; recipient=Chaos@example.com\r\n"
                        + "Subject: Test\r\n\r\nBody\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8)))).parse();
        boolean chaosEnabled = Config.getServer().isChaosHeaders();
        Config.getServer().getMap().put("chaosHeaders", true);
        Session.pinLogContext(connection.getSession()); // As EmailReceipt does for inbound connections.
        try {
            new DovecotStorageProcessor(delivery).saveToLmtp(connection, parser, Config.getServer());

            // Queuing the retry builds a new session; the inbound UID must stay on the log lines.
            assertEquals(connection.getSession().getUID(), org.apache.logging.log4j.ThreadContext.get("aCode"));
            assertEquals(List.of("first@example.com"), delivered);
            var queued = queue.list(0, 10, QueueListFilter.activeOnly()).items();
            assertEquals(1, queued.size());
            assertEquals("lmtp", queued.getFirst().getProtocol());
            assertEquals(List.of("chaos@example.com"), queued.getFirst().getPayload().getSession().getEnvelopes().getFirst().getRcpts());
        } finally {
            Config.getServer().getMap().put("chaosHeaders", chaosEnabled);
            Session.unpinLogContext();
            for (var item : queue.list(0, 10, QueueListFilter.activeOnly()).items()) {
                Files.deleteIfExists(Path.of(item.getPayload().getSession().getEnvelopes().getFirst().getFile()));
            }
            Files.deleteIfExists(original);
        }
    }

    @Test
    void submittedMailGoesInlineToLocalMailboxesAndToTheQueueForExternalOnes() throws Exception {
        useLmtp(true);
        List<String> delivered = new ArrayList<>();
        Connection connection = createSubmission(List.of("bob@example.com", "x@example.net"));
        MessageEnvelope envelope = connection.getSession().getEnvelopes().getLast();
        Path original = Path.of(envelope.getFile());
        envelope.setMessageSource(new RefCountedFileMessageSource(original));

        assertTrue(processorWithLookup(delivered, false).process(connection, null));
        assertSame(envelope, connection.getSession().getEnvelopes().getLast());
        new RelayMessage(connection).setRelayConfig(outboundMx()).relay();

        assertEquals(List.of("bob@example.com"), delivered);
        assertEquals(List.of("mx x@example.net"), queuedRecipients());
        assertTrue(Files.exists(original), "the received envelope still holds its message");
        connection.getSession().close();
        assertFalse(Files.exists(original), "the message is freed once the session ends");
    }

    @Test
    void submittedMailForLocalMailboxesOnlyIsNotRelayed() throws Exception {
        useLmtp(true);
        List<String> delivered = new ArrayList<>();
        Connection connection = createSubmission(List.of("bob@example.com", "alice@example.com"));
        connection.getSession().getEnvelopes().getLast().addBotAddress("bot@example.com", "session").addRcpt("bot@example.com");

        assertTrue(processorWithLookup(delivered, false).process(connection, null));
        new RelayMessage(connection).setRelayConfig(outboundMx()).relay();

        assertEquals(List.of("bob@example.com", "alice@example.com"), delivered);
        assertEquals(List.of(), queuedRecipients());
        connection.getSession().close();
    }

    @Test
    void submittedMailQueuedForLmtpIsNotQueuedForItsOwnMxToo() throws Exception {
        useLmtp(false);
        Connection connection = createSubmission(List.of("bob@example.com", "x@example.net"));

        assertTrue(processorWithLookup(new ArrayList<>(), false).process(connection, null));
        new RelayMessage(connection).setRelayConfig(outboundMx()).relay();

        assertEquals(List.of("lmtp bob@example.com", "mx x@example.net"), queuedRecipients());
        connection.getSession().close();
    }

    @Test
    void submittedMailIsRefusedWhileTheLookupFails() throws Exception {
        useLmtp(true);
        List<String> delivered = new ArrayList<>();
        Connection connection = createSubmission(List.of("bob@example.com", "x@example.net"));

        assertThrows(IOException.class, () -> processorWithLookup(delivered, true).process(connection, null));

        assertEquals(List.of(), delivered);
        assertEquals(List.of(), queuedRecipients());
        connection.getSession().close();
    }

    @Test
    void anAliasAndItsMailboxGetOneCopy() throws Exception {
        useLmtp(true);
        List<String> delivered = new ArrayList<>();
        Connection connection = createSubmission(List.of("robert@example.com", "bob@example.com"));

        assertTrue(processorWithLookup(delivered, false).process(connection, null));
        new RelayMessage(connection).setRelayConfig(outboundMx()).relay();

        assertEquals(List.of("bob@example.com"), delivered);
        assertEquals(List.of(), queuedRecipients());
        connection.getSession().close();
    }

    private static void useLmtp(boolean inline) {
        Config.getServer().getDovecot().getMap().put("saveLmtp", java.util.Map.of("enabled", true, "inline", inline));
    }

    private static BasicConfig outboundMx() {
        return new BasicConfig(java.util.Map.of("outboundEnabled", true, "outboundMxEnabled", true,
                "disableRelayHeader", true));
    }

    /**
     * Processor whose lookup knows the users of example.com, and robert as an alias of bob.
     */
    private static DovecotStorageProcessor processorWithLookup(List<String> delivered, boolean lookupFails) {
        var delivery = new PooledLmtpDelivery() {
            @Override public boolean deliver(Session session, long attempts, int delay) {
                var tx = new EnvelopeTransactionList();
                for (String recipient : session.getEnvelopes().getLast().getRcpts()) {
                    delivered.add(recipient);
                    tx.addTransaction("LMTP", "RCPT TO:<" + recipient + ">", "250 Delivered");
                }
                session.getSessionTransactionList().addEnvelope(tx);
                return true;
            }
        };
        var lookup = new SqlUserLookup((com.zaxxer.hikari.HikariDataSource) null, "") {
            @Override public Optional<UserRecord> lookup(String address) {
                if (lookupFails) throw new IllegalStateException("SQL user lookup unavailable");
                return address.endsWith("@example.com")
                        ? Optional.of(new UserRecord(address, "/", 1, 1, "")) : Optional.empty();
            }
            @Override public Optional<String> resolveAlias(String address) {
                return address.equals("robert@example.com") ? Optional.of("bob@example.com") : Optional.empty();
            }
        };
        return new DovecotStorageProcessor(delivery) {
            @Override protected SqlUserLookup getUserLookup() { return lookup; }
        };
    }

    private Connection createSubmission(List<String> recipients) throws IOException {
        Connection connection = createInboundConnection(recipients);
        connection.getSession().setDirection(EmailDirection.OUTBOUND).setAuth(true);
        return connection;
    }

    /**
     * Lists the queued deliveries as protocol and recipient, deleting their files.
     */
    private List<String> queuedRecipients() throws IOException {
        List<String> queued = new ArrayList<>();
        for (var item : queue.list(0, 10, QueueListFilter.activeOnly()).items()) {
            for (MessageEnvelope envelope : item.getPayload().getSession().getEnvelopes()) {
                envelope.getRcpts().forEach(recipient -> queued.add(item.getProtocol() + " " + recipient));
                Files.deleteIfExists(Path.of(envelope.getFile()));
            }
        }
        return queued.stream().sorted().toList();
    }

    private Connection createInboundConnection(List<String> recipients) throws IOException {
        Session session = new Session();
        session.setUID("dovecot-lda-test-" + System.nanoTime());
        session.setDirection(EmailDirection.INBOUND);
        MessageEnvelope envelope = new MessageEnvelope()
                .setMail("sender@example.com")
                .setRcpts(new ArrayList<>(recipients));
        Path tempFile = Files.createTempFile("dovecot-lda-storage-", ".eml");
        Files.writeString(tempFile, "From: sender@example.com\r\nTo: user@example.com\r\nSubject: Test\r\n\r\nBody\r\n");
        envelope.setFile(tempFile.toString());
        session.addEnvelope(envelope);
        return new Connection(session);
    }

    @Test
    void filterLocalRecipientsKeepsOnlyLocalUsers() {
        List<String> filtered = DovecotStorageProcessor.filterLocalRecipients(
                List.of("tony@example.com", "external@example.org", "pepper@example.com"),
                recipient -> recipient.endsWith("@example.com"));
        assertEquals(List.of("tony@example.com", "pepper@example.com"), filtered);
    }

    @Test
    void filterLocalRecipientsKeepsRecipientsWhenLookupFails() {
        List<String> filtered = DovecotStorageProcessor.filterLocalRecipients(
                List.of("tony@example.com", "external@example.org"),
                recipient -> {
                    throw new IllegalStateException("SQL user lookup unavailable");
                });
        assertEquals(List.of("tony@example.com", "external@example.org"), filtered);
    }
}