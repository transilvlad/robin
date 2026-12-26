package com.mimecast.robin.storage;

import com.mimecast.robin.config.ConfigLoader;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Factories;
import com.mimecast.robin.mime.EmailParser;
import com.mimecast.robin.queue.InMemoryQueueDatabase;
import com.mimecast.robin.queue.PersistentQueue;
import com.mimecast.robin.queue.QueueListFilter;
import com.mimecast.robin.queue.RelaySession;
import com.mimecast.robin.queue.relay.RelayMessage;
import com.mimecast.robin.sasl.SqlUserLookup;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.RefCountedFileMessageSource;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.connection.ConnectionMock;
import com.mimecast.robin.smtp.extension.server.ServerData;
import com.mimecast.robin.smtp.io.LineInputStream;
import com.mimecast.robin.smtp.session.EmailDirection;
import com.mimecast.robin.smtp.session.Session;
import com.mimecast.robin.smtp.transaction.EnvelopeTransactionList;
import com.mimecast.robin.smtp.verb.Verb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Every recipient of a message is handled once, whatever the mailbox backend, and a failure is reported to
 * the sender of the message that failed.
 * <p>The users are those of example.com, of which missing has no mailbox at the backend. Bob is also robert,
 * who is an alias of team too, and partner is an alias of an address elsewhere.
 */
@Isolated
class MailboxDeliveryTest {
    private static final Map<String, String> ALIASES = Map.of(
            "robert@example.com", "bob@example.com", "partner@example.com", "partner@example.net",
            "team@example.com", "robert@example.com");

    enum Backend { LMTP, LDA, STALWART }

    @TempDir
    Path directory;
    private final List<String> imported = new ArrayList<>();
    private PersistentQueue<RelaySession> queue;
    private Connection connection;
    private String failingSender;
    private String refusal = "550 5.1.1 No mailbox";
    private boolean lookupDown;
    private boolean aliasesDown;

    @BeforeEach
    void setUp() throws Exception {
        ConfigLoader.load("src/test/resources/cfg/");
        PersistentQueue.getInstance().close();
        Factories.setQueueDatabase(InMemoryQueueDatabase::new);
        queue = PersistentQueue.getInstance();
        Config.getServer().getMap().put("chaosHeaders", true);
        Config.getServer().getMap().put("relay", Map.of("enabled", true, "outboundEnabled", true,
                "outboundMxEnabled", true, "disableRelayHeader", true));
        connection = new Connection(new Session().setDirection(EmailDirection.INBOUND));
    }

    @AfterEach
    void tearDown() throws Exception {
        for (var item : queue.list(0, 100, QueueListFilter.activeOnly()).items()) {
            for (var envelope : item.getPayload().getSession().getEnvelopes()) {
                if (envelope.getFile() != null) Files.deleteIfExists(Path.of(envelope.getFile()));
            }
        }
        queue.clear();
        queue.close();
        Factories.setQueueDatabase(null);
        connection.getSession().close();
        ConfigLoader.load("src/test/resources/cfg/");
    }

    static Stream<Arguments> failures() {
        List<Arguments> arguments = new ArrayList<>();
        for (Backend backend : Backend.values()) {
            for (boolean routing : new boolean[]{false, true}) {
                for (int messages = 2; messages <= 3; messages++) {
                    for (int failing = 1; failing <= messages; failing++) {
                        arguments.add(Arguments.of(backend, routing, messages, failing));
                    }
                }
            }
        }
        return arguments.stream();
    }

    @ParameterizedTest
    @MethodSource("failures")
    void onlyTheSenderOfTheMessageThatFailedIsNotified(Backend backend, boolean routing, int messages, int failing)
            throws Exception {
        use(backend, true, routing);
        behaviour("bounce");
        failingSender = "sender" + failing + "@example.org";

        for (int i = 1; i <= messages; i++) {
            receive("sender" + i + "@example.org", List.of("missing@example.com", "bob@example.com"));
            assertTrue(processor(backend).process(connection, chaos()));
        }

        var items = queue.list(0, 10, QueueListFilter.activeOnly()).items();
        assertEquals(1, items.size());
        MessageEnvelope notice = items.getFirst().getPayload().getSession().getEnvelopes().getFirst();
        assertEquals("", notice.getMail());
        assertEquals(List.of(failingSender), notice.getRcpts());
        String report = new String(notice.readMessageBytes(), StandardCharsets.UTF_8);
        assertTrue(report.contains("Final-Recipient: RFC822; missing@example.com"), report);
        assertTrue(report.contains("Subject: Message of " + failingSender), report);
    }

    @ParameterizedTest
    @CsvSource({"false", "true"})
    void aFailureWithoutAReplyIsNotReportedWithTheReasonOfAnEarlierMessage(boolean routing) throws Exception {
        use(Backend.LMTP, true, routing);
        Config.getServer().getDovecot().getMap().put("failureBehaviour", "bounce");
        failingSender = "first@example.org";
        receive(failingSender, List.of("missing@example.com"));
        assertTrue(processor(Backend.LMTP).process(connection, null));

        receive("second@example.org", List.of("bob@example.com"));
        assertTrue(new DovecotStorageProcessor(new PooledLmtpDelivery() {
            @Override
            public boolean deliver(Session local, long attempts, int delay) {
                return false;
            }
        }).process(connection, null));

        List<String> second = new ArrayList<>();
        for (var item : queue.list(0, 10, QueueListFilter.activeOnly()).items()) {
            MessageEnvelope notice = item.getPayload().getSession().getEnvelopes().getFirst();
            if (notice.getRcpts().contains("second@example.org")) {
                second.add(new String(notice.readMessageBytes(), StandardCharsets.UTF_8));
            }
        }
        assertEquals(1, second.size());
        assertTrue(second.getFirst().contains("Diagnostic-Code: SMTP; 451 4.4.2 Delivery not confirmed"), second.getFirst());
    }

    static Stream<Arguments> recipients() {
        List<List<String>> lists = List.of(
                List.of("alice@example.com", "missing@example.com"),
                List.of("x@example.net"),
                List.of("alice@example.com", "missing@example.com", "x@example.net"),
                List.of("robert@example.com", "bob@example.com"),
                List.of("Bob@example.com", "bob@example.com", "bob@EXAMPLE.com", "ROBERT@example.com"),
                List.of("X@example.net", "x@example.net", "x@EXAMPLE.net", "Bob@example.com", "bob@example.com"),
                List.of("partner@example.com"),
                List.of("partner@example.com", "robert@example.com", "x@example.net", "partner@example.net"),
                List.of("bot@example.com"),
                List.of("bot@example.com", "alice@example.com"),
                List.of("bot@example.com", "x@example.net"));
        List<Arguments> arguments = new ArrayList<>();
        for (Backend backend : List.of(Backend.LMTP, Backend.STALWART)) {
            for (int mode = 0; mode < 8; mode++) {
                boolean routing = (mode & 1) != 0;
                boolean submitted = (mode & 2) != 0;
                for (List<String> list : lists) {
                    // Without routing an incoming message is only accepted for local mailboxes.
                    if (routing || submitted || list.stream().map(MailboxDeliveryTest::resolve)
                            .allMatch(MailboxDeliveryTest::isLocal)) {
                        arguments.add(Arguments.of(backend, routing, submitted, (mode & 4) != 0, list));
                    }
                }
            }
        }
        return arguments.stream();
    }

    @ParameterizedTest
    @MethodSource("recipients")
    void everyRecipientIsHandledOnce(Backend backend, boolean routing, boolean submitted, boolean inline,
                                     List<String> recipients) throws Exception {
        use(backend, inline, routing);
        failingSender = "sender@example.org";
        connection.getSession().setDirection(submitted ? EmailDirection.OUTBOUND : EmailDirection.INBOUND);
        receive(failingSender, recipients);

        assertTrue(processor(backend).process(connection, null));
        new RelayMessage(connection).relay();

        // Stalwart is not offered submitted mail without routing: the MX of the domain brings it back.
        boolean relayed = backend == Backend.STALWART && submitted && !routing;
        String protocol = backend == Backend.LMTP ? "lmtp " : "stalwart-direct ";
        // By address: a mailbox is the same in any case, and elsewhere only the domain is known to be.
        Map<String, String> expected = new LinkedHashMap<>();
        for (String recipient : recipients.stream().filter(recipient -> !recipient.startsWith("bot@"))
                .map(MailboxDeliveryTest::resolve).map(recipient -> routing ? recipient.toLowerCase(Locale.ROOT) : recipient).toList()) {
            boolean elsewhere = relayed || !isLocal(recipient);
            String[] parts = recipient.split("@");
            expected.putIfAbsent((elsewhere ? parts[0] : parts[0].toLowerCase(Locale.ROOT)) + "@" + parts[1].toLowerCase(Locale.ROOT),
                    (elsewhere ? "mx " : inline && !recipient.startsWith("missing@") ? "imported " : protocol) + recipient);
        }
        assertEquals(expected.values().stream().sorted().toList(), handled());
    }

    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void withoutALookupEveryRecipientIsOfferedAndSubmittedMailIsRelayedToo(boolean submitted, boolean inline) throws Exception {
        use(Backend.LMTP, inline, false);
        Config.getServer().getDovecot().getMap().put("userLookup", false);
        connection.getSession().setDirection(submitted ? EmailDirection.OUTBOUND : EmailDirection.INBOUND);
        receive("sender@example.org", List.of("robert@example.com", "Bob@example.com", "x@example.net", "bot@example.com"));

        assertTrue(processor(Backend.LMTP).process(connection, null));
        new RelayMessage(connection).relay();

        String offered = inline ? "imported " : "lmtp ";
        List<String> expected = new ArrayList<>(List.of(offered + "bob@example.com", offered + "x@example.net"));
        if (submitted) {
            // Whether the case of the local part matters is not known here, so the relay gets both.
            expected.addAll(List.of("mx Bob@example.com", "mx bob@example.com", "mx x@example.net"));
        }
        assertEquals(expected.stream().sorted().toList(), handled());
    }

    @ParameterizedTest
    @CsvSource({"false, 250", "true, 451"})
    void aFailingLookupDefersSubmittedMailOnly(boolean submitted, String reply) throws Exception {
        use(Backend.LMTP, true, false);
        lookupDown = true;
        connection.getSession().setDirection(submitted ? EmailDirection.OUTBOUND : EmailDirection.INBOUND);

        assertEquals(reply, send(Backend.LMTP, List.of("alice@example.com", "bob@example.com")));

        assertEquals(submitted ? List.of() : List.of("imported alice@example.com", "imported bob@example.com"), handled());
    }

    static Stream<Arguments> backendsBothWays() {
        return Stream.of(Backend.values()).flatMap(backend -> Stream.of(Arguments.of(backend, false), Arguments.of(backend, true)));
    }

    @ParameterizedTest
    @MethodSource("backendsBothWays")
    void aFailingAliasLookupDefersTheMessage(Backend backend, boolean submitted) throws Exception {
        use(backend, true, false);
        aliasesDown = true;
        connection.getSession().setDirection(submitted ? EmailDirection.OUTBOUND : EmailDirection.INBOUND);

        assertEquals("451", send(backend, List.of("alice@example.com", "x@example.net")));

        assertEquals(List.of(), handled());
    }

    @ParameterizedTest
    @CsvSource({"LMTP, retry, 451 4.2.2 Mailbox full", "LMTP, retry, 550 5.1.1 No mailbox",
            "LMTP, bounce, 451 4.2.2 Mailbox full", "LMTP, bounce, 550 5.1.1 No mailbox",
            "STALWART, retry, 451 4.2.2 Mailbox full", "STALWART, bounce, 451 4.2.2 Mailbox full"})
    void aRefusedRecipientIsRetriedOrBouncedAsConfiguredAndTheClientIsTold250(Backend backend, String behaviour,
                                                                             String reply) throws Exception {
        use(backend, true, false);
        behaviour(behaviour);
        refusal = reply;
        failingSender = "sender@example.org";

        assertEquals("250", send(backend, List.of("alice@example.com", "missing@example.com")));

        String protocol = backend == Backend.LMTP ? "lmtp " : "stalwart-direct ";
        assertEquals(List.of("imported alice@example.com",
                behaviour.equals("bounce") ? "mx sender@example.org" : protocol + "missing@example.com"), handled());
        if (behaviour.equals("bounce")) {
            assertTrue(notice().contains("Diagnostic-Code: SMTP; " + reply), notice());
        }
    }

    @Test
    void submittedMailForAMailboxThatRefusesItBouncesToItsSenderAndIsRelayedToTheOthers() throws Exception {
        use(Backend.LMTP, true, false);
        behaviour("bounce");
        failingSender = "sender@example.org";
        connection.getSession().setDirection(EmailDirection.OUTBOUND);

        assertEquals("250", send(Backend.LMTP, List.of("missing@example.com", "alice@example.com", "x@example.net")));

        assertEquals(List.of("imported alice@example.com", "mx sender@example.org", "mx x@example.net"), handled());
        assertTrue(notice().contains("Final-Recipient: RFC822; missing@example.com"), notice());
    }

    @Test
    void twoBackendsDeliverToTheSameMailboxes() throws Exception {
        use(Backend.LMTP, true, false);
        Config.getServer().getDovecot().getMap().put("userLookup", false);
        Config.getServer().getStalwart().getMap().put("enabled", true);
        MessageEnvelope envelope = receive("sender@example.org", List.of("team@example.com"));

        assertTrue(processor(Backend.LMTP).process(connection, null));
        assertTrue(processor(Backend.STALWART).process(connection, null));

        assertEquals(List.of("imported robert@example.com", "imported robert@example.com"), handled());
        assertEquals(List.of("robert@example.com"), envelope.getRelayRecipients());
    }

    @ParameterizedTest
    @CsvSource({"LMTP, true, retry", "LMTP, true, bounce", "LMTP, false, retry",
            "LDA, true, retry", "LDA, true, bounce", "LDA, false, retry",
            "STALWART, true, retry", "STALWART, true, bounce", "STALWART, false, retry"})
    void theReceivedMessageIsFreedOnceTheSessionEnds(Backend backend, boolean inline, String behaviour) throws Exception {
        use(backend, inline, false);
        behaviour(behaviour);
        failingSender = "sender@example.org";
        MessageEnvelope envelope = receive(failingSender, List.of("missing@example.com", "bob@example.com"));
        Path received = Files.write(directory.resolve("received.eml"), envelope.readMessageBytes());
        RefCountedFileMessageSource source = new RefCountedFileMessageSource(received);
        envelope.setFile(received.toString()).setMessageSource(source);

        assertTrue(processor(backend).process(connection, chaos()));
        new RelayMessage(connection).relay();

        assertEquals(1, source.getRefCount());
        assertTrue(Files.exists(received));
        connection.getSession().close();
        assertFalse(Files.exists(received));
    }

    @ParameterizedTest
    @CsvSource({"LMTP, true, false", "LMTP, false, false", "STALWART, true, false", "STALWART, false, false",
            "LDA, false, false", "LMTP, true, true", "STALWART, true, true"})
    void incomingRelayGetsResolvedRecipientsWithoutBots(Backend backend, boolean inline, boolean header) throws Exception {
        use(backend, inline, false);
        Config.getServer().getMap().put("relay", Map.of("enabled", true, "inboundEnabled", !header,
                "disableRelayHeader", !header, "host", "relay.example.org", "port", 25, "protocol", "esmtp"));
        EmailParser parser = parser("X-Robin-Relay: relay.example.org:25\r\n");

        receive("sender@example.org", List.of("robert@example.com", "bot@example.com", "alice@example.com"));
        assertTrue(processor(backend).process(connection, parser));
        new RelayMessage(connection, parser).relay();
        assertEquals(List.of("esmtp alice@example.com", "esmtp bob@example.com"),
                handled().stream().filter(entry -> entry.startsWith("esmtp ")).toList());

        queue.clear();
        receive("sender@example.org", List.of("bot@example.com"));
        assertTrue(processor(backend).process(connection, parser));
        new RelayMessage(connection, parser).relay();
        assertEquals(0, queue.size(), "a bot address alone leaves nothing to relay");
    }

    @Test
    void ldaDeliversToMailboxesAndLeavesTheReceivedRecipientsAlone() throws Exception {
        use(Backend.LDA, true, false);
        failingSender = "sender@example.org";
        List<String> received = List.of("robert@example.com", "bot@example.com", "missing@example.com");
        MessageEnvelope envelope = receive(failingSender, received);

        assertTrue(processor(Backend.LDA).process(connection, chaos()));

        assertEquals(received, envelope.getRcpts());
        assertEquals(List.of("dovecot-lda missing@example.com"), handled());
    }

    @Test
    void submittedMailKeptInTheSentFolderIsRelayedToResolvedRecipients() throws Exception {
        use(Backend.LDA, false, false);
        connection.getSession().setDirection(EmailDirection.OUTBOUND);
        receive("alice@example.com", List.of("partner@example.com", "bot@example.com", "x@example.net"));

        assertTrue(processor(Backend.LDA).process(connection, null));
        new RelayMessage(connection).relay();

        assertEquals(List.of("mx partner@example.net", "mx x@example.net"),
                handled().stream().filter(entry -> entry.startsWith("mx ")).toList());
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void ldaIsGivenTheMessageBeingReceived() throws Exception {
        use(Backend.LDA, true, false);
        Path binary = Files.writeString(directory.resolve("lda"), "#!/bin/sh\ncat > \"$0.$2.$4\"\n");
        Files.setPosixFilePermissions(binary, PosixFilePermissions.fromString("rwx------"));
        Config.getServer().getDovecot().getMap().put("saveLda", Map.of("enabled", true, "inline", true,
                "ldaBinary", binary.toString(), "inboxFolder", "INBOX", "ldaTimeoutSeconds", 30));

        for (String sender : List.of("first@example.org", "second@example.org")) {
            receive(sender, List.of("bob@example.com"));
            assertTrue(processor(Backend.LDA).process(connection, null));
            assertTrue(Files.readString(directory.resolve("lda." + sender + ".bob@example.com"))
                    .contains("Subject: Message of " + sender));
        }
    }

    private static void use(Backend backend, boolean inline, boolean routing) {
        var server = Config.getServer();
        server.getMap().put("recipientRouting", Map.of("enabled", routing));
        server.getDovecot().getMap().put("failureBehaviour", "retry");
        server.getDovecot().getMap().put("saveLmtp", Map.of("enabled", backend == Backend.LMTP, "inline", inline));
        server.getDovecot().getMap().put("saveLda", Map.of("enabled", backend == Backend.LDA, "inline", inline,
                "ldaBinary", "missing-lda-binary", "inboxFolder", "INBOX", "sentFolder", "Sent"));
        server.getStalwart().getMap().put("enabled", backend == Backend.STALWART);
        server.getStalwart().getMap().put("inline", inline);
        server.getStalwart().getMap().put("failureBehaviour", "retry");
    }

    private static void behaviour(String behaviour) {
        Config.getServer().getDovecot().getMap().put("failureBehaviour", behaviour);
        Config.getServer().getStalwart().getMap().put("failureBehaviour", behaviour);
    }

    /**
     * Receives a message with DATA, from storage to relay.
     *
     * @return Code of the reply to the client.
     */
    private String send(Backend backend, List<String> recipients) throws Exception {
        Config.getServer().getStorage().getMap().put("path", directory.toString());
        List<Callable<StorageProcessor>> processors = List.copyOf(Factories.getStorageProcessors());
        Factories.setStorageProcessors(List.of(() -> processor(backend)));
        ConnectionMock client = new ConnectionMock(new StringBuilder("Subject: Test\r\n\r\nBody\r\n.\r\n"));
        client.setSocket(new Socket());
        client.getSession().setDirection(connection.getSession().getDirection());
        connection = client;
        receive("sender@example.org", recipients).setBytes(null);
        try {
            new ServerData().process(connection, new Verb("DATA"));
            List<String> replies = client.getOutput().lines().toList();
            assertEquals(2, replies.size(), replies.toString());
            assertTrue(replies.getFirst().startsWith("354 "), replies.toString());
            return replies.getLast().substring(0, 3);
        } finally {
            Factories.setStorageProcessors(processors);
        }
    }

    /**
     * Gets the only notification queued.
     */
    private String notice() throws IOException {
        List<MessageEnvelope> notices = queue.list(0, 10, QueueListFilter.activeOnly()).items().stream()
                .map(item -> item.getPayload().getSession().getEnvelopes().getFirst())
                .filter(envelope -> envelope.getMail().isEmpty()).toList();
        assertEquals(1, notices.size());
        return new String(notices.getFirst().readMessageBytes(), StandardCharsets.UTF_8);
    }

    /**
     * Adds a message to the session, as DATA does after its recipients were accepted.
     */
    private MessageEnvelope receive(String sender, List<String> recipients) throws IOException {
        MessageEnvelope envelope = new MessageEnvelope().setMail(sender)
                .setBytes(("Subject: Message of " + sender + "\r\n\r\nBody\r\n").getBytes(StandardCharsets.UTF_8));
        for (String recipient : recipients) {
            if (recipient.startsWith("bot@")) {
                envelope.addBotAddress(recipient, "session").addRcpt(recipient);
            } else if (Config.getServer().getMap().get("recipientRouting").equals(Map.of("enabled", true))) {
                String target = resolve(recipient).toLowerCase(Locale.ROOT);
                envelope.addRoutedRecipients(Map.of(target, isLocal(target)));
            } else {
                envelope.addRcpt(recipient);
            }
        }
        connection.getSession().addEnvelope(envelope);
        return envelope;
    }

    private static String resolve(String recipient) {
        return ALIASES.getOrDefault(recipient.toLowerCase(Locale.ROOT), recipient);
    }

    private static boolean isLocal(String recipient) {
        return recipient.toLowerCase(Locale.ROOT).endsWith("@example.com");
    }

    /**
     * Gets the chaos headers that stand in for the LDA process, which fails for one sender's message only.
     */
    private EmailParser chaos() throws IOException {
        String sender = connection.getSession().getEnvelopes().getLast().getMail();
        return parser("X-Robin-Chaos: DovecotLdaClient; recipient=bob@example.com; exitCode=0\r\n"
                + "X-Robin-Chaos: DovecotLdaClient; recipient=missing@example.com; exitCode="
                + (sender.equals(failingSender) ? 67 : 0) + "\r\n");
    }

    private static EmailParser parser(String headers) throws IOException {
        return new EmailParser(new LineInputStream(new ByteArrayInputStream(
                (headers + "Subject: Test\r\n\r\nBody\r\n").getBytes(StandardCharsets.UTF_8)))).parse();
    }

    /**
     * Lists what became of each recipient: imported, or queued with the protocol.
     */
    private List<String> handled() {
        List<String> handled = new ArrayList<>();
        imported.forEach(recipient -> handled.add("imported " + recipient));
        for (var item : queue.list(0, 100, QueueListFilter.activeOnly()).items()) {
            item.getPayload().getSession().getEnvelopes().forEach(envelope -> envelope.getRcpts()
                    .forEach(recipient -> handled.add(item.getProtocol() + " " + recipient)));
        }
        return handled.stream().sorted().toList();
    }

    private StorageProcessor processor(Backend backend) {
        SqlUserLookup lookup = new SqlUserLookup((com.zaxxer.hikari.HikariDataSource) null, "") {
            @Override
            public Optional<UserRecord> lookup(String address) {
                if (lookupDown) {
                    throw new IllegalStateException("SQL user lookup unavailable");
                }
                return isLocal(address) && !ALIASES.containsKey(address.toLowerCase(Locale.ROOT))
                        ? Optional.of(new UserRecord(address, "/", 1, 1, "")) : Optional.empty();
            }

            @Override
            public Optional<String> resolveAlias(String address) {
                if (aliasesDown) {
                    throw new IllegalStateException("SQL alias lookup unavailable");
                }
                return Optional.ofNullable(ALIASES.get(address.toLowerCase(Locale.ROOT)));
            }
        };
        if (backend == Backend.STALWART) {
            return new StalwartStorageProcessor(new StalwartDirectDelivery((com.mimecast.robin.storage.stalwart.StalwartApiClient) null) {
                @Override
                public boolean deliver(Session local, long attempts, int delay) {
                    return MailboxDeliveryTest.this.deliver(local, "RCPT");
                }
            }) {
                protected SqlUserLookup getUserLookup() {
                    return lookup;
                }
            };
        }
        return new DovecotStorageProcessor(new PooledLmtpDelivery() {
            @Override
            public boolean deliver(Session local, long attempts, int delay) {
                return MailboxDeliveryTest.this.deliver(local, "LMTP");
            }
        }) {
            @Override
            protected SqlUserLookup getUserLookup() {
                return lookup;
            }
        };
    }

    private boolean deliver(Session local, String command) {
        MessageEnvelope envelope = local.getEnvelopes().getLast();
        var transactions = new EnvelopeTransactionList();
        boolean delivered = true;
        for (String recipient : envelope.getRcpts()) {
            boolean fails = envelope.getMail().equals(failingSender) && recipient.startsWith("missing@");
            delivered &= !fails;
            if (!fails) {
                imported.add(recipient);
            }
            transactions.addTransaction(command, "RCPT TO:<" + recipient + ">",
                    fails ? refusal : "250 2.1.5 Delivered", fails);
        }
        local.getSessionTransactionList().addEnvelope(transactions);
        return delivered;
    }
}
