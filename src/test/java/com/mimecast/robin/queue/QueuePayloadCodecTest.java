package com.mimecast.robin.queue;

import com.mimecast.robin.config.BasicConfig;
import com.mimecast.robin.config.assertion.AssertConfig;
import com.mimecast.robin.config.assertion.MimeConfig;
import com.mimecast.robin.config.assertion.external.ExternalConfig;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.security.SecurityPolicy;
import com.mimecast.robin.smtp.session.EmailDirection;
import com.mimecast.robin.smtp.session.Session;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InvalidClassException;
import java.io.ObjectOutputStream;
import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QueuePayloadCodecTest {

    @Test
    void relaySessionRoundTripPreservesDeliveryState() {
        Session session = new Session()
                .setDirection(EmailDirection.OUTBOUND)
                .setUID("session-1")
                .setMx(List.of("mx1.example.com", "mx2.example.com"))
                .setRetry(2)
                .setDelay(3)
                .setTimeout(4000)
                .setExtendedTimeout(5000)
                .setConnectTimeout(6000)
                .setBind("192.0.2.10")
                .setRdns("rdns.example.com")
                .setAddr("192.0.2.11")
                .setFriendRdns("client.example.com")
                .setFriendAddr("192.0.2.20")
                .setFriendInRbl(true)
                .setFriendRbl("zen.spamhaus.org")
                .setBlackholed(true)
                .setPort(2525)
                .setHelo("helo.example.com")
                .setLhlo("lhlo.example.com")
                .setEhlo("ehlo.example.com")
                .setEhloSize(12345L)
                .setEhloTls(true)
                .setSmtpUtf8(true)
                .setEhlo8bit(true)
                .setEhloBinary(true)
                .setEhloBdat(true)
                .setEhloLog("LHLO")
                .setEhloAuth(List.of("PLAIN", "LOGIN"))
                .setTls(true)
                .setStartTls(true)
                .setSecurityPolicy(SecurityPolicy.opportunistic("mx1.example.com"))
                .setSecurePort(true)
                .setAuthBeforeTls(true)
                .setAuth(true)
                .setAuthLoginCombined(true)
                .setAuthLoginRetry(true)
                .setUsername("user")
                .setPassword("pass")
                .setBehaviour(List.of("EHLO", "MAIL"));
        session.putMagic("customKey", "customValue");
        session.saveResults("query", List.of(Map.of("answer", "42")));

        MessageEnvelope envelope = new MessageEnvelope()
                .setMail("sender@example.com")
                .setRcpts(new ArrayList<>(List.of("recipient@example.com")))
                .setFile("/tmp/queue-test.eml")
                .setBytes("body".getBytes(StandardCharsets.UTF_8))
                .setChunkSize(4096)
                .setPrependHeaders(true);
        envelope.addHeader("X-Test", "1");
        session.addEnvelope(envelope);

        RelaySession relaySession = new RelaySession(session)
                .setProtocol("lmtp")
                .setMailbox("Inbox")
                .setPoolKey("primary");
        relaySession.bumpRetryCount();

        byte[] encoded = QueuePayloadCodec.serialize(relaySession);
        RelaySession restored = QueuePayloadCodec.deserialize(encoded);

        assertEquals(relaySession.getUID(), restored.getUID());
        assertEquals("lmtp", restored.getProtocol());
        assertEquals("Inbox", restored.getMailbox());
        assertEquals("primary", restored.getPoolKey());
        assertEquals(1, restored.getRetryCount());
        assertEquals(relaySession.getMaxRetryCount(), restored.getMaxRetryCount());
        assertTrue(restored.getLastRetryTime() > 0);

        assertNotNull(restored.getSession());
        assertEquals(EmailDirection.OUTBOUND, restored.getSession().getDirection());
        assertEquals("session-1", restored.getSession().getUID());
        assertEquals(List.of("mx1.example.com", "mx2.example.com"), restored.getSession().getMx());
        assertEquals(2525, restored.getSession().getPort());
        assertEquals("192.0.2.10", restored.getSession().getBind());
        assertEquals("LHLO", restored.getSession().getEhloLog());
        assertEquals(List.of("PLAIN", "LOGIN"), restored.getSession().getEhloAuth());
        assertTrue(restored.getSession().isTls());
        assertFalse(restored.getSession().isAuth());
        assertFalse(restored.getSession().isStartTls());
        assertEquals("", restored.getSession().getUsername());
        assertEquals("", restored.getSession().getPassword());
        assertEquals(SecurityPolicy.PolicyType.OPPORTUNISTIC, restored.getSession().getSecurityPolicy().getType());
        assertEquals("mx1.example.com", restored.getSession().getSecurityPolicy().getMxHostname());
        assertTrue(restored.getSession().getMagic().isEmpty());
        assertTrue(restored.getSession().getSavedResults().isEmpty());

        MessageEnvelope restoredEnvelope = restored.getSession().getEnvelopes().getFirst();
        assertEquals("sender@example.com", restoredEnvelope.getMail());
        assertEquals(List.of("recipient@example.com"), restoredEnvelope.getRcpts());
        assertEquals("/tmp/queue-test.eml", restoredEnvelope.getFile());
        assertEquals("1", restoredEnvelope.getHeaders().get("X-Test"));
        assertTrue(restoredEnvelope.isPrependHeaders());
        assertEquals(4096, restoredEnvelope.getChunkSize());
    }

    @Test
    void theTlsRequirementOfAConfiguredServerIsKeptInTheQueue() {
        for (boolean required : new boolean[]{false, true}) {
            RelaySession relaySession = new RelaySession(new Session().setTlsRequired(required));

            RelaySession restored = QueuePayloadCodec.deserialize(QueuePayloadCodec.serialize(relaySession));

            assertEquals(required, restored.getSession().isTlsRequired());
            assertEquals(required, restored.getSession().isTls());
            assertNull(restored.getOwedNotificationError());

            relaySession.owesNotifications("550 5.1.1 Refused", 2, List.of(new RelaySession.OwedRecipient(0, "a@example.com", "Refused")));
            restored = QueuePayloadCodec.deserialize(QueuePayloadCodec.serialize(relaySession));

            assertEquals(required, restored.getSession().isTlsRequired());
            assertEquals("550 5.1.1 Refused", restored.getOwedNotificationError());
            assertEquals(1, restored.getOwedRecipients().size());
        }
    }

    @Test
    void theHostNamesOfServersListedByAddressAreKeptInTheQueue() {
        Map<String, String> hostnames = Map.of("192.0.2.25", "mx1.example.com", "2001:db8::25", "mx2.example.com");
        for (boolean required : new boolean[]{false, true}) {
            RelaySession relaySession = new RelaySession(new Session().setMx(List.of("192.0.2.25", "2001:db8::25"))
                    .setMxHostnames(hostnames).setTlsRequired(required));

            RelaySession restored = QueuePayloadCodec.deserialize(QueuePayloadCodec.serialize(relaySession));

            assertEquals(hostnames, restored.getSession().getMxHostnames());
            assertEquals(required, restored.getSession().isTlsRequired());
            assertNull(restored.getOwedNotificationError());

            relaySession.owesNotifications("550 5.1.1 Refused", 2, List.of(new RelaySession.OwedRecipient(0, "a@example.com", "Refused")));
            restored = QueuePayloadCodec.deserialize(QueuePayloadCodec.serialize(relaySession));

            assertEquals(hostnames, restored.getSession().getMxHostnames());
            assertEquals(1, restored.getOwedRecipients().size());
        }
        // A session without any is written as before, for the nodes of an earlier version.
        assertEquals(QueuePayloadCodec.serialize(new RelaySession(new Session().setUID("same"))).length,
                QueuePayloadCodec.serialize(new RelaySession(new Session().setUID("same").setMxHostnames(Map.of()))).length);
        assertEquals(Map.of(), QueuePayloadCodec.<RelaySession>deserialize(QueuePayloadCodec.serialize(
                new RelaySession(new Session().setTlsRequired(true)))).getSession().getMxHostnames());
    }

    @Test
    void queueRetriesDoNotAddConnectionAttempts() {
        // Earlier versions stored the queue retry count as the session's connection attempts.
        Session session = new Session().setMx(List.of("lmtp1.example.com", "lmtp2.example.com")).setRetry(7);
        RelaySession relaySession = new RelaySession(session).bumpRetryCount().bumpRetryCount();
        assertEquals(7, session.getRetry(), "A queue retry leaves the session's connection attempts alone");

        RelaySession restored = QueuePayloadCodec.deserialize(QueuePayloadCodec.serialize(relaySession));

        assertEquals(2, restored.getRetryCount());
        assertEquals(0, restored.getSession().getRetry());
    }

    @Test
    void relayPayloadDoesNotContainSubmissionOrQuerySecrets() {
        Session session = new Session().setUsername("private-principal")
                .setPassword("private-password").setAuth(true);
        session.putMagic("password", "private-magic-secret");
        session.saveResults("credentials", List.of(Map.of("password", "private-query-secret")));

        String encoded = new String(QueuePayloadCodec.serialize(new RelaySession(session)),
                StandardCharsets.ISO_8859_1);

        assertFalse(encoded.contains("private-principal"));
        assertFalse(encoded.contains("private-password"));
        assertFalse(encoded.contains("private-magic-secret"));
        assertFalse(encoded.contains("private-query-secret"));
    }

    @Test
    void payloadsOfRobinsClassesAndTheJdksValuesAreRead() throws Exception {
        MessageEnvelope envelope = new MessageEnvelope().setMail("sender@example.com").setFile("/tmp/store/queue/a.eml");
        envelope.setRcpts(new ArrayList<>(List.of("a@example.com", "b@example.com")));
        envelope.addScanResult(Map.of("scanner", "rspamd", "score", 4.5, "symbols",
                List.of(Map.of("name", "BAYES_HAM", "score", new BigDecimal("-3.0"))),
                "checked", Instant.ofEpochSecond(1000), "seen", new ConcurrentHashMap<>(Map.of("a", 1L))));
        Session session = new Session().setUID("session-1").setMx(List.of("example.com"));
        session.addEnvelope(envelope);
        session.getSessionTransactionList().addTransaction("SMTP", "220 mx.example.com ESMTP", false);
        RelaySession relaySession = new RelaySession(session).setProtocol("mx");

        RelaySession compact = QueuePayloadCodec.deserialize(QueuePayloadCodec.serialize(relaySession));
        assertEquals(4.5, compact.getSession().getEnvelopes().getFirst().getScanResults().getFirst().get("score"));

        // Written by earlier versions as the whole object.
        var bytes = new ByteArrayOutputStream();
        bytes.write(0);
        try (var output = new ObjectOutputStream(bytes)) {
            output.writeObject(relaySession);
        }
        RelaySession legacy = QueuePayloadCodec.deserialize(bytes.toByteArray());
        assertEquals(List.of("a@example.com", "b@example.com"), legacy.getSession().getEnvelopes().getFirst().getRcpts());
        assertEquals("session-1", legacy.getSession().getUID());
    }

    @Test
    void aPayloadWrittenBeforeOwedRecipientsWereKeptOwesNone() throws Exception {
        MessageEnvelope envelope = new MessageEnvelope().addRcpt("a@example.com");
        RelaySession relaySession = new RelaySession(new Session().setUID("session-1").addEnvelope(envelope));
        var owedRecipients = RelaySession.class.getDeclaredField("owedRecipients");
        owedRecipients.setAccessible(true);
        owedRecipients.set(relaySession, null); // As Java deserialization leaves a field its stream lacks.
        var bytes = new ByteArrayOutputStream();
        bytes.write(0);
        try (var output = new ObjectOutputStream(bytes)) {
            output.writeObject(relaySession);
        }

        RelaySession legacy = QueuePayloadCodec.deserialize(bytes.toByteArray());

        assertEquals(List.of(), legacy.getOwedRecipients());
        legacy.getRejection(legacy.getSession().getEnvelopes().getFirst(), "a@example.com");
    }

    @Test
    void owedNotificationsAreKeptOnlyWhenOwed() {
        RelaySession delivering = QueuePayloadCodec.deserialize(QueuePayloadCodec.serialize(
                new RelaySession(new Session().setUID("delivering"))));
        assertEquals(null, delivering.getOwedNotificationError());
        assertEquals(0, delivering.getNotificationAttempts());

        RelaySession owing = QueuePayloadCodec.deserialize(QueuePayloadCodec.serialize(
                new RelaySession(new Session().setUID("owing")).owesNotifications("550 5.1.1 Missing", 3,
                        List.of(new RelaySession.OwedRecipient(0, "one@example.net", "550 5.1.1 Missing"),
                                new RelaySession.OwedRecipient(1, "two@example.net", "552 5.2.2 Full")))));
        assertEquals("550 5.1.1 Missing", owing.getOwedNotificationError());
        assertEquals(3, owing.getNotificationAttempts());
        assertEquals(List.of(new RelaySession.OwedRecipient(0, "one@example.net", "550 5.1.1 Missing"),
                new RelaySession.OwedRecipient(1, "two@example.net", "552 5.2.2 Full")), owing.getOwedRecipients());
        assertEquals("owing", owing.getSession().getUID());
    }

    @Test
    void payloadsHoldingOtherClassesAreNotRead() {
        // A class Robin never queues, standing in for one whose reading runs code.
        File foreign = new File("/etc/passwd");
        var error = assertThrows(QueuePayloadException.class,
                () -> QueuePayloadCodec.deserialize(QueuePayloadCodec.serialize(new ArrayList<>(List.of(foreign)))));
        assertInstanceOf(InvalidClassException.class, error.getCause());

        MessageEnvelope envelope = new MessageEnvelope().setMail("sender@example.com");
        envelope.addScanResult(Map.of("file", foreign));
        Session session = new Session().setUID("session-2");
        session.addEnvelope(envelope);
        byte[] payload = QueuePayloadCodec.serialize(new RelaySession(session));
        error = assertThrows(QueuePayloadException.class,
                () -> QueuePayloadCodec.deserialize(payload));
        assertInstanceOf(InvalidClassException.class, error.getCause());
    }

    @Test
    void aCountBeyondThePayloadsSizeIsRefusedBeforeItIsAllocated() {
        Session session = new Session().setUID("session-3").setMx(List.of("mx.example.test"));
        session.setProtocols(new String[]{"TLSv1.3"});
        byte[] payload = QueuePayloadCodec.serialize(new RelaySession(session));

        for (String entry : List.of("TLSv1.3", "mx.example.test")) {
            byte[] corrupt = payload.clone();
            // The count of a list comes before the length of its first entry.
            int count = new String(corrupt, StandardCharsets.ISO_8859_1).indexOf(entry) - 2 * Integer.BYTES;
            corrupt[count] = 0x7f;
            assertThrows(QueuePayloadException.class, () -> QueuePayloadCodec.deserialize(corrupt), entry);
        }
    }

    @Test
    void configurationAnEnvelopeHoldsKeepsTheSerialVersionOfEarlierReleases() throws Exception {
        Map<Class<?>, Long> released = Map.of(
                AssertConfig.class, -5313349816586226384L,
                MimeConfig.class, 2215182797146831448L,
                BasicConfig.class, -3066739134155692712L,
                ExternalConfig.class, 5485044686494333352L);
        for (Map.Entry<Class<?>, Long> entry : released.entrySet()) {
            // Declared, so a change to the class does not change it.
            Field declared = entry.getKey().getDeclaredField("serialVersionUID");
            declared.setAccessible(true);
            assertEquals(entry.getValue(), declared.getLong(null), entry.getKey().getName());
        }
    }

    @Test
    void envelopesWithAssertionsQueuedByEarlierReleasesAreRead() throws Exception {
        // Queued in September 2026, before assertion configuration classes gained fields.
        byte[] payload = Files.readAllBytes(Path.of("src/test/resources/queue/envelope-with-assertions.payload"));

        RelaySession relaySession = QueuePayloadCodec.deserialize(payload);

        assertEquals("tony@example.com", relaySession.getSession().getEnvelopes().getFirst().getRcpts().getFirst());
        assertNotNull(relaySession.getSession().getEnvelopes().getFirst().getAssertions());
    }
}
