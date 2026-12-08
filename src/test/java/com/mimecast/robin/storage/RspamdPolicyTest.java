package com.mimecast.robin.storage;

import com.google.gson.Gson;
import com.mimecast.robin.config.ConfigLoader;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.connection.ConnectionMock;
import com.mimecast.robin.smtp.session.EmailDirection;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
class RspamdPolicyTest {
    @TempDir
    Path directory;
    private MockWebServer scanner;
    private ConnectionMock connection;
    private MessageEnvelope envelope;

    @BeforeEach
    void start() throws Exception {
        scanner = new MockWebServer();
        scanner.start();
        Files.writeString(directory.resolve("server.json5"), new Gson().toJson(Map.of("rspamd",
                Map.of("enabled", true, "host", "127.0.0.1", "port", scanner.getPort(), "discardEnabled", false))));
        Config.initServer(directory.resolve("server.json5").toString());
        connection = new ConnectionMock(new StringBuilder());
        connection.getSession().setAuth(true).setUsername("alice@example.com").setDirection(EmailDirection.OUTBOUND)
                .setEhlo("verified-helo.example");
        envelope = new MessageEnvelope().setMail("alice@example.com")
                .setRcpts(List.of("one@example.net", "two@example.net"))
                .setBytes("From: alice@example.com\r\nSubject: sample\r\n\r\nbody\r\n".getBytes(StandardCharsets.US_ASCII))
                .setFile(directory.resolve("input.eml").toString());
        connection.getSession().addEnvelope(envelope);
    }

    @AfterEach
    void stop() throws Exception {
        if (envelope.getMessageSource() != null) envelope.getMessageSource().release();
        scanner.shutdown();
        ConfigLoader.load("src/test/resources/cfg/");
    }

    @Test
    void authoritativeActionOverridesNumericThresholdAndIncludesVerifiedSmtpContext() throws Exception {
        respond(999, "no action", Map.of());
        assertTrue(new SpamStorageProcessor().process(connection, null));
        assertFalse(envelope.isBlackholed());
        var request = scanner.takeRequest();
        assertEquals("alice@example.com", request.getHeader("User"));
        assertEquals("verified-helo.example", request.getHeader("Helo"));
        assertEquals(List.of("one@example.net", "two@example.net"), request.getHeaders().values("RCPT"));
        assertEquals("outbound", request.getHeader("MTA-Tag"));
    }

    @Test
    void softRejectDefersAndDiscardDisabledRejectsWithoutLosingMessage() throws Exception {
        respond(0, "soft reject", Map.of());
        assertFalse(new SpamStorageProcessor().process(connection, null));
        assertTrue(connection.getOutput().contains("451 4.7.1"));
        assertTrue(connection.isSmtpResponseSent());
        respond(0, "discard", Map.of());
        assertFalse(new SpamStorageProcessor().process(connection, null));
        assertFalse(envelope.isBlackholed());
        assertTrue(connection.getOutput().contains("541 5.7.1"));
    }

    @ParameterizedTest
    @CsvSource({"continue,true,none", "defer,false,451", "reject,false,550"})
    void appliesConfiguredFailureActionWhenRspamdIsUnavailable(String action, boolean expected, String smtpCode)
            throws Exception {
        Config.getServer().getRspamd().getMap().put("onFailure", action);
        scanner.shutdown();

        assertEquals(expected, new SpamStorageProcessor().process(connection, null));
        if (!smtpCode.equals("none")) {
            assertTrue(connection.getOutput().startsWith(smtpCode));
            assertTrue(connection.isSmtpResponseSent());
        }
        Map<?, ?> result = envelope.getScanResults().getFirst();
        assertEquals("failed", result.get("state"));
        assertEquals(action.equals("continue") ? "none" : action, result.get("action"));
        assertEquals("scan_failure", ((Map<?, ?>) result.get("error")).get("code"));
        assertEquals(action.equals("continue") ? "continued_without_verdict"
                : action.equals("defer") ? "deferred" : "rejected", result.get("handling"));
    }

    @Test
    void failOpenRemovesForgedRobinAuthenticationResultsEvenWhenTraceHeadersAreDisabled() throws Exception {
        connection.getSession().setDirection(EmailDirection.INBOUND);
        Config.getServer().getRspamd().getMap().put("onFailure", "continue");
        Config.getServer().getMap().put("traceHeaders",
                Map.of("authenticationResults", false, "spam", false));
        String authservId = Config.getServer().getHostname();
        envelope.setBytes(("Authentication-Results: " + authservId + "; spf=pass smtp.mailfrom=forged@example.com\r\n"
                + "Authentication-Results: other.example; dkim=pass\r\nSubject: sample\r\n\r\nbody\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        scanner.shutdown();

        assertTrue(new SpamStorageProcessor().process(connection, null));

        String message = new String(envelope.readMessageBytes(), StandardCharsets.US_ASCII);
        assertFalse(message.contains(authservId + "; spf=pass"), message);
        assertFalse(message.contains("forged@example.com"), message);
        assertTrue(message.contains("Authentication-Results: other.example; dkim=pass"), message);
    }

    @Test
    void requiredSigningCannotFailOpenWhenRspamdIsUnavailable() throws Exception {
        Config.getServer().getRspamd().getMap().put("onFailure", "continue");
        Config.getServer().getRspamd().getMap().put("requireDkimSigning", true);
        scanner.shutdown();

        assertFalse(new SpamStorageProcessor().process(connection, null));
        assertTrue(connection.getOutput().startsWith("451"));
        assertEquals("defer", envelope.getScanResults().getFirst().get("action"));
    }

    @Test
    void requiredSigningMustHaveFreshRspamdOutputAndAppliesActualWireSignature() throws Exception {
        Config.getServer().getRspamd().getMap().put("requireDkimSigning", true);
        respond(0, "no action", Map.of());
        assertFalse(new SpamStorageProcessor().process(connection, null));
        assertTrue(connection.getOutput().startsWith("451"));
        connection.resetSmtpResponseSent();

        respond(0, "no action", Map.of("milter", Map.of("add_headers",
                Map.of("DKIM-Signature", Map.of("value", "v=1; d=example.com; b=synthetic", "order", 0)))));
        assertTrue(new SpamStorageProcessor().process(connection, null));
        assertTrue(new String(envelope.readMessageBytes(), StandardCharsets.US_ASCII).startsWith("DKIM-Signature:"));
    }

    @Test
    void requiredSigningCannotBeBypassedByDisablingScannerAndUnauthenticatedUserIsNotForwarded() throws Exception {
        Config.getServer().getRspamd().getMap().put("requireDkimSigning", true);
        Config.getServer().getRspamd().getMap().put("enabled", false);
        assertFalse(new SpamStorageProcessor().process(connection, null));
        assertTrue(connection.getOutput().startsWith("451"));
        connection.getSession().setAuth(false);
        Config.getServer().getRspamd().getMap().put("enabled", true);
        respond(0, "no action", Map.of());
        assertTrue(new SpamStorageProcessor().process(connection, null));
        assertNull(scanner.takeRequest().getHeader("User"));
    }

    @ParameterizedTest
    @CsvSource({"reject,0", "soft reject,0", "discard,0", "no action,99"})
    void tagOnlyAcceptsEveryVerdictAndKeepsTraceHeaders(String action, double score) throws Exception {
        connection.getSession().setAuth(false).setDirection(EmailDirection.INBOUND);
        Config.getServer().getRspamd().getMap().put("onSpam", "tag");
        Config.getServer().getRspamd().getMap().put("discardEnabled", true);
        respond(score, action, Map.of());

        assertTrue(new SpamStorageProcessor().process(connection, null));

        assertFalse(connection.isSmtpResponseSent());
        assertFalse(envelope.isBlackholed());
        String message = new String(envelope.readMessageBytes(), StandardCharsets.US_ASCII);
        assertTrue(message.contains("X-Spam-Status:"), message);
        assertTrue(message.contains("action=\"" + action + "\""), message);
        assertEquals(Set.of("reject", "discard").contains(action), message.contains("X-Spam-Flag: YES"), message);
        assertEquals(action, envelope.getScanResults().getFirst().get("action"));
    }

    @Test
    void tagOnlyFailOpenRemovesForgedSpamVerdict() throws Exception {
        connection.getSession().setAuth(false).setDirection(EmailDirection.INBOUND);
        Config.getServer().getRspamd().getMap().put("onSpam", "tag");
        Config.getServer().getRspamd().getMap().put("onFailure", "continue");
        envelope.setBytes("X-Spam-Status: No, score=0.00\r\nX-Spam-Score: 0.00\r\nSubject: sample\r\n\r\nbody\r\n"
                .getBytes(StandardCharsets.US_ASCII));
        scanner.shutdown();

        assertTrue(new SpamStorageProcessor().process(connection, null));

        String message = new String(envelope.readMessageBytes(), StandardCharsets.US_ASCII);
        assertFalse(message.contains("X-Spam-"), message);
        assertTrue(message.contains("Subject: sample"), message);
    }

    @Test
    void tagOnlyMarksMilterRejectAsSpam() throws Exception {
        connection.getSession().setAuth(false).setDirection(EmailDirection.INBOUND);
        Config.getServer().getRspamd().getMap().put("onSpam", "tag");
        respond(0, "no action", Map.of("milter", Map.of("reject", "reject")));

        assertTrue(new SpamStorageProcessor().process(connection, null));

        String message = new String(envelope.readMessageBytes(), StandardCharsets.US_ASCII);
        assertTrue(message.contains("X-Spam-Status: Yes, score=0.00"), message);
        assertTrue(message.contains("action=\"reject\""), message);
        assertTrue(message.contains("X-Spam-Flag: YES"), message);
    }

    @Test
    void unknownOnSpamValueFailsInsteadOfGuessing() {
        Config.getServer().getRspamd().getMap().put("onSpam", "observe");
        respond(0, "no action", Map.of());
        assertThrows(IllegalArgumentException.class, () -> new SpamStorageProcessor().process(connection, null));
    }

    private void respond(double score, String action, Map<String, Object> extra) {
        Map<String, Object> response = new HashMap<>(extra);
        response.put("score", score);
        response.put("action", action);
        scanner.enqueue(new MockResponse().setBody(new Gson().toJson(response)));
    }
}
