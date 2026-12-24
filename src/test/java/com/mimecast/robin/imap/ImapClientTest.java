package com.mimecast.robin.imap;

import com.mimecast.robin.mime.parts.FileMimePart;
import com.mimecast.robin.mime.parts.MimePart;
import com.mimecast.robin.assertion.AssertException;
import com.mimecast.robin.assertion.client.imap.ImapExternalClient;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.session.Session;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.*;

class ImapClientTest {
    private static MimeMessage message(String raw) {
        return new MimeMessage((jakarta.mail.Session) null) {
            @Override
            public void writeTo(OutputStream output) throws IOException {
                output.write(raw.getBytes(StandardCharsets.US_ASCII));
            }
        };
    }

    @Test
    void returnedFilePartsRemainReadableUntilCallerCloses() throws Exception {
        ImapClient client = new ImapClient("imap.example.test", 993, "", "");
        List<MimePart> first = client.extractMimeParts(message("Content-Type: application/octet-stream\r\n\r\nHello"));
        List<MimePart> second = client.extractMimeParts(message("Content-Type: application/octet-stream\r\n\r\nWorld"));
        FileMimePart file = assertInstanceOf(FileMimePart.class, first.getFirst());
        Path path = file.getFile().toPath();
        try {
            client.close();
            assertArrayEquals("Hello".getBytes(StandardCharsets.US_ASCII), file.getBytes());
            assertArrayEquals(file.getBytes(), file.getBytes());
            assertArrayEquals("World".getBytes(StandardCharsets.US_ASCII), second.getFirst().getBytes());
        } finally {
            file.close();
            for (MimePart part : second) if (part instanceof FileMimePart binary) binary.close();
        }
        assertFalse(Files.exists(path));
    }

    @Test
    void descriptorsKeepWrappersAndUseDecodedContentAndHashes() {
        ImapClient client = new ImapClient("imap.example.test", 993, "", "");
        var result = client.extractParts(message("Content-Type: multipart/mixed; boundary=b\r\n\r\n"
                + "--b\r\nContent-Type: text/plain; charset=Shift_JIS\r\nContent-Transfer-Encoding: base64\r\n\r\ngqA=\r\n"
                + "--b\r\nContent-Type: application/octet-stream\r\nContent-Transfer-Encoding: base64\r\n\r\nSGVsbG8=\r\n"
                + "--b--\r\n"));
        assertEquals(3, result.size());
        assertEquals("", result.getFirst().body());
        assertEquals(0, result.getFirst().size());
        assertTrue(result.getFirst().hashes().isEmpty());
        assertEquals("\u3042", result.get(1).body());
        assertEquals("Hello", result.get(2).body());
        assertEquals(5, result.get(2).size());
        assertEquals("GF+NsyJx/iX1Yab8k4suJkMG7DBO2lGAB9F2SCY4GWk=", result.get(2).hashes().get("sha256"));
    }

    @Test
    void failedSerializationHasNoPartialSuccess() {
        ImapClient client = new ImapClient("imap.example.test", 993, "", "");
        MimeMessage failure = new MimeMessage((jakarta.mail.Session) null) {
            @Override
            public void writeTo(OutputStream output) throws IOException, MessagingException {
                output.write("Content-Type: text/plain\r\n\r\nPartial".getBytes(StandardCharsets.US_ASCII));
                throw new IOException("Synthetic write failure");
            }
        };
        assertTrue(client.extractParts(failure).isEmpty());
        assertTrue(client.extractMimeParts(failure).isEmpty());
        assertTrue(client.extractParts(null).isEmpty());
    }

    @Test
    void actualExternalAssertionMatchesDecodedBodyHeadersAndBinaryHash() throws Exception {
        ImapExternalClient assertion = new ImapExternalClient();
        assertion.setConnection(new Connection(new Session()));
        Method verify = ImapExternalClient.class.getDeclaredMethod(
                "verifyParts", jakarta.mail.Message.class, ImapClient.class, List.class);
        verify.setAccessible(true);
        ImapClient client = new ImapClient("imap.example.test", 993, "", "");
        MimeMessage raw = message("Content-Type: multipart/mixed; boundary=b\r\n\r\n"
                + "--b\r\nContent-Type: text/plain; charset=Shift_JIS\r\nContent-Transfer-Encoding: base64\r\n\r\ngqA=\r\n"
                + "--b\r\nContent-Type: application/octet-stream\r\n\r\nHello\r\n--b--\r\n");
        List<Map<String, Object>> specifications = List.of(
                Map.of("headers", List.of(List.of("Content-Type: text/plain")), "body", List.of(List.of("\u3042"))),
                Map.of("headers", List.of(List.of("Content-Type: application/octet-stream")),
                        "hashes", Map.of("sha256", Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256")
                                .digest("Hello\r\n".getBytes(StandardCharsets.US_ASCII))))),
                Map.of("headers", List.of(List.of("Content-Type: multipart/mixed"))));
        assertEquals(true, verify.invoke(assertion, raw, client, specifications));
        assertEquals(false, verify.invoke(assertion, raw, client,
                List.of(Map.of("body", List.of(List.of("not present"))))));
        assertEquals(false, verify.invoke(assertion, raw, client,
                List.of(Map.of("hashes", Map.of("sha256", "not a matching hash")))));
    }

    @Test
    void findByLooksUpTheReplyInsteadOfTheMessage() throws Exception {
        List<String> lookups = new java.util.ArrayList<>();
        MimeMessage dsn = new MimeMessage(null, new java.io.ByteArrayInputStream(
                "Subject: Delivery Status Notification (Failure)\r\n\r\nBody\r\n".getBytes(StandardCharsets.US_ASCII)));
        ImapClient stub = new ImapClient("imap.example.test", 993, "", "") {
            @Override
            public List<jakarta.mail.Message> fetchEmailsByHeader(String header, String messageId) {
                lookups.add(header + "=" + messageId);
                return "In-Reply-To".equals(header) ? List.of(dsn) : List.of();
            }
        };
        Session session = new Session().addEnvelope(new com.mimecast.robin.smtp.MessageEnvelope());
        ImapExternalClient assertion = new ImapExternalClient() {
            @Override
            protected ImapClient getClient() {
                return stub;
            }
        };
        assertion.setConnection(new Connection(session));
        assertion.setTransactionId(0);
        assertion.setConfig(new com.mimecast.robin.config.BasicConfig(Map.of(
                "type", "imap", "retry", 1, "findBy", "In-Reply-To",
                "matches", Map.of("headers", List.of(List.of("^subject: Delivery Status Notification"))))));

        assertion.run();

        assertEquals(List.of("In-Reply-To=" + session.getEnvelopes().getFirst().getMessageId()), lookups);
    }

    /**
     * Runs an IMAP assertion against a stub mailbox that returns the given copies on each lookup.
     */
    private static void runCount(Map<String, Object> config, List<List<jakarta.mail.Message>> lookups, List<Integer> deleted) throws Exception {
        java.util.Iterator<List<jakarta.mail.Message>> found = lookups.iterator();
        ImapClient stub = new ImapClient("imap.example.test", 993, "", "") {
            @Override
            public List<jakarta.mail.Message> fetchEmailsByHeader(String header, String messageId) {
                return found.hasNext() ? found.next() : List.of();
            }

            @Override
            public int deleteMessages(List<jakarta.mail.Message> messages) {
                deleted.add(messages.size());
                return messages.size();
            }
        };
        Map<String, Object> map = new java.util.HashMap<>(Map.of("retry", 3,
                "matches", Map.of("headers", List.of(List.of("^subject: Copy")))));
        map.putAll(config);
        run(map, stub);
    }

    /**
     * Runs an IMAP assertion with a client.
     */
    private static void run(Map<String, Object> config, ImapClient client) throws Exception {
        Session session = new Session().addEnvelope(new com.mimecast.robin.smtp.MessageEnvelope());
        session.addAssertions(new com.mimecast.robin.config.assertion.AssertConfig(Map.of("verifyFails", true)));
        ImapExternalClient assertion = new ImapExternalClient() {
            @Override
            protected ImapClient getClient() {
                return client;
            }
        };
        assertion.setConnection(new Connection(session));
        assertion.setTransactionId(0);
        Map<String, Object> map = new java.util.HashMap<>(Map.of("type", "imap", "delay", 0));
        map.putAll(config);
        assertion.setConfig(new com.mimecast.robin.config.BasicConfig(map));
        assertion.run();
    }

    @Test
    void absentFailsWhenTheMailboxCouldNotBeRead() throws Exception {
        int closed;
        try (var socket = new java.net.ServerSocket(0)) {
            closed = socket.getLocalPort();
        }
        ImapClient unreachable = new ImapClient("127.0.0.1", closed, "user", "password");

        AssertException e = assertThrows(AssertException.class, () -> run(Map.of("absent", true, "retry", 1), unreachable));

        assertTrue(e.getMessage().contains("could not be read"), e.getMessage());
    }

    @Test
    void absentPassesWhenTheMailboxWasReadAndHoldsNoSuchEmail() throws Exception {
        runCount(Map.of("absent", true, "retry", 1), List.of(List.of()), new java.util.ArrayList<>());
    }

    private static MimeMessage copy(String subject) throws MessagingException {
        return new MimeMessage(null, new java.io.ByteArrayInputStream(
                ("Subject: " + subject + "\r\n\r\nBody\r\n").getBytes(StandardCharsets.US_ASCII)));
    }

    @Test
    void countWaitsForEveryCopyAndDeletesThemAll() throws Exception {
        List<Integer> deleted = new java.util.ArrayList<>();
        runCount(Map.of("count", 2, "delete", true),
                List.of(List.of(copy("Copy")), List.of(copy("Copy"), copy("Copy"))), deleted);
        assertEquals(List.of(2), deleted);
    }

    @Test
    void countFailsAtOnceOnAnExtraCopy() throws MessagingException {
        List<List<jakarta.mail.Message>> lookups = new java.util.ArrayList<>(List.of(List.of(copy("Copy"), copy("Copy"))));
        AssertException e = assertThrows(AssertException.class,
                () -> runCount(Map.of("count", 1), lookups, new java.util.ArrayList<>()));
        assertTrue(e.getMessage().contains("found 2 emails when expecting 1"), e.getMessage());
    }

    @Test
    void countFailsWhenTooFewCopiesArriveOrOneDoesNotMatch() throws MessagingException {
        AssertException e = assertThrows(AssertException.class,
                () -> runCount(Map.of("count", 2), List.of(List.of(copy("Copy"))), new java.util.ArrayList<>()));
        assertTrue(e.getMessage().contains("found 0 of 2 emails"), e.getMessage());

        List<jakarta.mail.Message> mismatch = List.of(copy("Copy"), copy("Other"));
        List<List<jakarta.mail.Message>> lookups = List.of(mismatch, mismatch, mismatch);
        e = assertThrows(AssertException.class, () -> runCount(Map.of("count", 2), lookups, new java.util.ArrayList<>()));
        assertTrue(e.getMessage().contains("no header matched"), e.getMessage());
    }

    @Test
    void countMustBePositiveAndNotAbsent() {
        assertThrows(AssertException.class, () -> runCount(Map.of("count", 0), List.of(), new java.util.ArrayList<>()));
        assertThrows(AssertException.class, () -> runCount(Map.of("count", 1, "absent", true), List.of(), new java.util.ArrayList<>()));
    }
}
