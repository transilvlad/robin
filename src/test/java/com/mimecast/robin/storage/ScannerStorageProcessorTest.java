package com.mimecast.robin.storage;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.mimecast.robin.config.ConfigLoader;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.scanners.ExternalScannerClient;
import com.mimecast.robin.scanners.ScannerDeliveryMetadata;
import com.mimecast.robin.smtp.InMemoryMessageSource;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.connection.ConnectionMock;
import com.mimecast.robin.smtp.session.EmailDirection;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
class ScannerStorageProcessorTest {
    @TempDir
    Path dir;
    private ConnectionMock connection;
    private MessageEnvelope envelope;
    private static final byte[] MIME = ("From: forged@example.net\r\nMessage-ID: <untrusted>\r\n"
            + "X-Scanner-Result: forged\r\n\r\nunchanged body\r\n").getBytes(StandardCharsets.US_ASCII);

    @BeforeEach
    void start() throws Exception {
        Files.writeString(dir.resolve("server.json5"), "{}");
        Config.initServer(dir.resolve("server.json5").toString());
        connection = new ConnectionMock(new StringBuilder());
        connection.getSession().setDirection(EmailDirection.INBOUND).setAuth(false)
                .setUsername("unverified").setFriendAddr("192.0.2.1").setStartTls(true);
        envelope = new MessageEnvelope().setMail("").setRcpts(List.of("alice@example.org", "bob@example.org"))
                .setBytes(MIME).setFile(dir.resolve("original.eml").toString());
        connection.getSession().addEnvelope(envelope);
    }

    @AfterEach
    void stop() throws Exception {
        if (envelope.getMessageSource() != null) envelope.getMessageSource().release();
        ConfigLoader.load("src/test/resources/cfg/");
    }

    @Test
    void escalatesStagesInOrder() throws Exception {
        configure(List.of(policy("standard", "*", Map.of("stages", List.of(
                Map.of("stage", "first"), Map.of("stage", "second", "sharePreviousResults", true))))));
        List<JsonObject> requests = new ArrayList<>();
        List<String> stages = new ArrayList<>();
        ScannerStorageProcessor processor = processor((stage, request) -> {
            stages.add(stage.id());
            requests.add(request.deepCopy());
            return completed(request, "no_finding", "none");
        });
        assertTrue(processor.process(connection, null));
        assertEquals(List.of("first", "second"), stages);
        assertNotEquals(requests.getFirst().get("request_id"), requests.getLast().get("request_id"));
        assertEquals(0, requests.getFirst().getAsJsonArray("previous_results").size());
        assertEquals(1, requests.getLast().getAsJsonArray("previous_results").size());
        for (JsonObject request : requests) {
            assertEquals(envelope.getMessageId(), request.getAsJsonObject("message").get("id").getAsString());
            assertArrayEquals(MIME, Base64.getDecoder().decode(request.getAsJsonObject("message").get("mime_base64").getAsString()));
            assertEquals("", request.getAsJsonObject("envelope").get("mail_from").getAsString());
            assertEquals(2, request.getAsJsonObject("envelope").getAsJsonArray("recipients").size());
            assertTrue(request.getAsJsonObject("connection").get("tls").getAsBoolean());
            assertFalse(request.getAsJsonObject("connection").has("authenticated_user"));
            assertEquals("inline", request.get("mode").getAsString());
        }
        assertEquals(2, envelope.getScanResults().size());
    }

    @Test
    void eachScanRecordsTheHashOfTheBytesItsScannerReceived() throws Exception {
        Config.getServer().getMap().put("storage", Map.of("localMailbox", true));
        configure(List.of(policy("standard", "*", Map.of("allowedHeaders", List.of("X-Scanner-Result"),
                "stages", List.of(Map.of("stage", "first"), Map.of("stage", "second"))))));
        List<String> received = new ArrayList<>();
        assertTrue(processor((stage, request) -> {
            received.add(HexFormat.of().formatHex(ScannerDeliveryMetadata.sha256().digest(
                    Base64.getDecoder().decode(request.getAsJsonObject("message").get("mime_base64").getAsString()))));
            return stage.id().equals("second") ? tagged(request) : completed(request, "no_finding", "none");
        }).process(connection, null));

        assertFalse(Arrays.equals(MIME, envelope.readMessageBytes()), "Tagged after scanning");
        assertEquals(2, received.size());
        assertEquals(received.getFirst(), received.getLast(), "Every stage receives the message as received");
        for (Map<String, Object> scan : envelope.getScanResults()) {
            assertEquals(received.getFirst(), scan.get("message_sha256"));
        }
    }

    @Test
    void theMessageIsHashedWhileItIsSentRatherThanReadAgain() throws Exception {
        Config.getServer().getMap().put("storage", Map.of("localMailbox", true));
        configure(List.of(policy("standard", "*", Map.of("stages", List.of(Map.of("stage", "first"))))));
        AtomicInteger opened = new AtomicInteger();
        envelope.setReceivedMessageSource(new InMemoryMessageSource(MIME) {
            @Override
            public InputStream openStream() {
                opened.incrementAndGet();
                return super.openStream();
            }
        });
        assertTrue(processor((stage, request) -> completed(request, "no_finding", "none")).process(connection, null));

        assertEquals(1, opened.get(), "Read once, to send it to the scanner");
        assertEquals(HexFormat.of().formatHex(ScannerDeliveryMetadata.sha256().digest(MIME)),
                envelope.getScanResults().getFirst().get("message_sha256"));
    }

    @Test
    void theMessageIsHashedOnlyForCopiesStoredInLocalMailboxes() throws Exception {
        configure(List.of(policy("standard", "*", Map.of("stages", List.of(Map.of("stage", "first"))))));
        ScannerStorageProcessor processor = processor((stage, request) -> completed(request, "no_finding", "none"));
        assertTrue(processor.process(connection, null));
        assertFalse(envelope.getScanResults().getLast().containsKey("message_sha256"), "No local mailbox");

        Config.getServer().getMap().put("storage", Map.of("localMailbox", true));
        connection.getSession().setDirection(EmailDirection.OUTBOUND);
        assertTrue(processor.process(connection, null));
        assertFalse(envelope.getScanResults().getLast().containsKey("message_sha256"), "Stored in the outbox only");

        connection.getSession().setDirection(EmailDirection.INBOUND);
        assertTrue(processor.process(connection, null));
        assertTrue(envelope.getScanResults().getLast().containsKey("message_sha256"), "Stored in recipient mailboxes");
    }

    @Test
    void aFailedScanRecordsNoHash() throws Exception {
        configure(List.of(policy("standard", "*", Map.of("onFailure", "continue",
                "stages", List.of(Map.of("stage", "first"))))));
        assertTrue(processor((stage, request) -> {
            throw new IOException("offline");
        }).process(connection, null));

        assertFalse(envelope.getScanResults().getFirst().containsKey("message_sha256"));
    }

    @Test
    void observeModeRecordsOnly() throws Exception {
        configure(List.of(policy("standard", "*", Map.of("mode", "observe",
                "allowedHeaders", List.of("X-Scanner-Result")))));
        AtomicInteger calls = new AtomicInteger();
        assertTrue(processor((stage, request) -> {
            calls.incrementAndGet();
            return completed(request, "malicious", "reject");
        }).process(connection, null));
        assertEquals(1, calls.get());
        assertArrayEquals(MIME, envelope.readMessageBytes());
        assertEquals("none", envelope.getScanResults().getFirst().get("action"));
        assertEquals("", connection.getOutput());
    }

    @ParameterizedTest
    @CsvSource({"reject,550", "defer,451"})
    void terminalActionStopsChain(String action, String code) throws Exception {
        configure(List.of(policy("standard", "*", Map.of())));
        AtomicInteger calls = new AtomicInteger();
        assertFalse(processor((stage, request) -> {
            calls.incrementAndGet();
            return completed(request, "suspicious", action);
        }).process(connection, null));
        assertEquals(1, calls.get());
        assertTrue(connection.getOutput().startsWith(code));
        assertTrue(connection.isSmtpResponseSent());
        assertFalse(envelope.isBlackholed());
    }

    @Test
    void failuresStayDistinct() throws Exception {
        configure(List.of(policy("standard", "*", Map.of("onFailure", "continue", "onInconclusive", "continue",
                "stages", List.of(Map.of("stage", "first"), Map.of("stage", "second", "sharePreviousResults", true))))));
        assertTrue(processor((stage, request) -> {
            if (stage.id().equals("first")) throw new IOException("offline");
            assertEquals("failed", request.getAsJsonArray("previous_results").get(0).getAsJsonObject().get("state").getAsString());
            return completed(request, "inconclusive", "reject");
        }).process(connection, null));
        assertEquals("failed", envelope.getScanResults().getFirst().get("state"));
        Map<?, ?> result = (Map<?, ?>) envelope.getScanResults().getLast().get("result");
        assertEquals("inconclusive", result.get("verdict"));
        assertEquals("", connection.getOutput());
    }

    @Test
    void stageFailureOverrideContinuesDespiteFailClosedPolicyDefault() throws Exception {
        configure(List.of(policy("standard", "*", Map.of("stages", List.of(
                Map.of("stage", "first", "onFailure", "continue"), Map.of("stage", "second"))))));
        List<String> stages = new ArrayList<>();
        assertTrue(processor((stage, request) -> {
            stages.add(stage.id());
            if (stage.id().equals("first")) throw new IOException("offline");
            return completed(request, "no_finding", "none");
        }).process(connection, null));
        assertEquals(List.of("first", "second"), stages);
        assertEquals("none", envelope.getScanResults().getFirst().get("action"));
        assertEquals("failed", envelope.getScanResults().getFirst().get("state"));
    }

    @Test
    void overloadContinuesWithExplicitBypassAndHttpStatus() throws Exception {
        configure(List.of(policy("standard", "*", Map.of("onFailure", "continue"))));
        assertTrue(processor((stage, request) -> {
            throw new ExternalScannerClient.HttpStatusException(429);
        }).process(connection, null));
        Map<?, ?> result = envelope.getScanResults().getFirst();
        assertEquals("failed", result.get("state"));
        assertEquals("none", result.get("action"));
        assertEquals("continued_without_verdict", result.get("handling"));
        Map<?, ?> error = (Map<?, ?>) result.get("error");
        assertEquals("scanner_overloaded", error.get("code"));
        assertEquals(429, error.get("http_status"));
    }

    @Test
    void stageFailureOverrideDefersDespiteFailOpenPolicyDefault() throws Exception {
        configure(List.of(policy("standard", "*", Map.of("onFailure", "continue", "stages", List.of(
                Map.of("stage", "first", "onFailure", "defer"), Map.of("stage", "second"))))));
        AtomicInteger calls = new AtomicInteger();
        assertFalse(processor((stage, request) -> {
            calls.incrementAndGet();
            throw new IOException("offline");
        }).process(connection, null));
        assertEquals(1, calls.get());
        assertTrue(connection.getOutput().startsWith("451"));
        assertEquals("defer", envelope.getScanResults().getFirst().get("action"));
    }

    @Test
    void requiredStageRunsAfterEarlierFindingAndItsFailureDefersDelivery() throws Exception {
        configure(List.of(policy("standard", "*", Map.of("stages", List.of(
                Map.of("stage", "first"),
                Map.of("stage", "second", "required", true))))));
        List<String> stages = new ArrayList<>();

        assertFalse(processor((stage, request) -> {
            stages.add(stage.id());
            if (stage.id().equals("first")) {
                return completed(request, "suspicious", "tag");
            }
            throw new IOException("required scanner offline");
        }).process(connection, null));

        assertEquals(List.of("first", "second"), stages);
        assertTrue(connection.getOutput().startsWith("451"));
        assertEquals("tag", envelope.getScanResults().getFirst().get("action"));
        assertEquals("defer", envelope.getScanResults().getLast().get("action"));
    }

    @Test
    void requiredStageRunsInObserveModeAfterEarlierTerminalRecommendation() throws Exception {
        configure(List.of(policy("standard", "*", Map.of("mode", "observe", "stages", List.of(
                Map.of("stage", "first"),
                Map.of("stage", "second", "required", true))))));
        List<String> stages = new ArrayList<>();

        assertTrue(processor((stage, request) -> {
            stages.add(stage.id());
            return completed(request, stage.id().equals("first") ? "malicious" : "no_finding",
                    stage.id().equals("first") ? "reject" : "none");
        }).process(connection, null));

        assertEquals(List.of("first", "second"), stages);
        assertEquals(List.of("none", "none"), envelope.getScanResults().stream()
                .map(result -> result.get("action")).toList());
    }

    @Test
    void stageInconclusiveOverrideUsesItsOwnAction() throws Exception {
        configure(List.of(policy("standard", "*", Map.of("onInconclusive", "continue", "stages", List.of(
                Map.of("stage", "first", "onInconclusive", "defer"), Map.of("stage", "second"))))));
        AtomicInteger calls = new AtomicInteger();
        assertFalse(processor((stage, request) -> {
            calls.incrementAndGet();
            return completed(request, "inconclusive", "none");
        }).process(connection, null));
        assertEquals(1, calls.get());
        assertTrue(connection.getOutput().startsWith("451"));
        assertEquals("defer", envelope.getScanResults().getFirst().get("action"));
    }

    @Test
    void invalidResultsDefer() throws Exception {
        configure(List.of(policy("standard", "*", Map.of())));
        for (String responseType : List.of("pending", "mismatch", "hold", "inconclusive", "failed")) {
            connection.resetSmtpResponseSent();
            assertFalse(processor((stage, request) -> {
                JsonObject response = completed(request, responseType.equals("inconclusive") ? "inconclusive" : "suspicious",
                        responseType.equals("hold") ? "hold" : "none");
                switch (responseType) {
                    case "pending" -> {
                        response.addProperty("state", "queued");
                        response.remove("result");
                    }
                    case "mismatch" -> response.addProperty("request_id", UUID.randomUUID().toString());
                    case "failed" -> {
                        response.addProperty("state", "failed");
                        response.remove("result");
                        response.add("error", new Gson().toJsonTree(Map.of("code", "offline", "retryable", true)));
                    }
                }
                return response;
            }).process(connection, null));
            assertTrue(connection.isSmtpResponseSent());
        }
        assertEquals(5, connection.getOutput().lines().filter(line -> line.startsWith("451")).count());
        assertTrue(envelope.getScanResults().stream().anyMatch(result -> result.containsKey("policy_error")));
    }

    @ParameterizedTest
    @CsvSource({"hold,continue,451", "quarantine,continue,451", "quarantine,defer,451", "quarantine,reject,550"})
    void aRecommendationToKeepTheMessageBackIsNeverDelivered(String recommendation, String onFailure, String code) throws Exception {
        configure(List.of(policy("standard", "*", Map.of("onFailure", onFailure))));

        assertFalse(processor((stage, request) -> completed(request, "malicious", recommendation)).process(connection, null));

        assertTrue(connection.getOutput().startsWith(code), connection.getOutput());
        assertEquals("unsupported_action", envelope.getScanResults().getFirst().get("policy_error"));
    }

    @Test
    void aMappedRecommendationToKeepTheMessageBackFollowsItsMapping() throws Exception {
        configure(List.of(policy("standard", "*", Map.of("onFailure", "continue", "actions", Map.of("quarantine", "tag"),
                "allowedHeaders", List.of("X-Scanner-Result")))));

        assertTrue(processor((stage, request) -> completed(request, "malicious", "quarantine")).process(connection, null));

        assertEquals("tag", envelope.getScanResults().getFirst().get("action"));
    }

    @Test
    void strictestGroupDecisionWins() throws Exception {
        envelope.setRcpts(List.of("alice@example.org", "bob@other.org"));
        configure(List.of(policy("first-policy", "example.org", Map.of()),
                policy("second-policy", "other.org", Map.of("stages", List.of(Map.of("stage", "second"))))));
        List<String> scopes = new ArrayList<>();
        assertFalse(processor((stage, request) -> {
            scopes.add(request.getAsJsonObject("policy").get("scope").getAsString());
            assertEquals(1, request.getAsJsonObject("envelope").getAsJsonArray("recipients").size());
            assertTrue(request.getAsJsonArray("previous_results").isEmpty());
            return completed(request, "malicious", stage.id().equals("first") ? "defer" : "reject");
        }).process(connection, null));
        assertEquals(List.of("first-policy", "second-policy"), scopes);
        assertTrue(connection.getOutput().startsWith("550"));
        assertEquals(2, envelope.getScanResults().size());
    }

    @Test
    void appliesOnlyAllowedTags() throws Exception {
        configure(List.of(policy("standard", "*", Map.of("allowedHeaders", List.of("X-Scanner-Result")))));
        assertTrue(processor((stage, request) -> tagged(request)).process(connection, null));
        String message = new String(envelope.readMessageBytes(), StandardCharsets.US_ASCII);
        assertTrue(message.startsWith("x-scanner-result: verified\r\n"));
        assertFalse(message.contains("forged\r\n"));
        assertFalse(message.contains("Authentication-Results:"));
        assertTrue(message.endsWith("\r\n\r\nunchanged body\r\n"));
    }

    @Test
    void acceptsEmptyTagValues() throws Exception {
        configure(List.of(policy("standard", "*", Map.of("allowedHeaders", List.of("X-Scanner-Empty", "X-Scanner-Space")))));
        assertTrue(processor((stage, request) -> {
            JsonObject response = completed(request, "suspicious", "tag");
            response.getAsJsonObject("result").add("headers", new Gson().toJsonTree(List.of(
                    Map.of("name", "X-Scanner-Empty", "value", ""),
                    Map.of("name", "X-Scanner-Space", "value", " "))));
            return response;
        }).process(connection, null));
        String message = new String(envelope.readMessageBytes(), StandardCharsets.US_ASCII);
        assertTrue(message.startsWith("x-scanner-empty: \r\nx-scanner-space:  \r\n"));
        assertTrue(message.endsWith("\r\n\r\nunchanged body\r\n"));
    }

    @Test
    void conflictingTagsDeliverUntagged() throws Exception {
        envelope.setRcpts(List.of("alice@example.org", "bob@other.org"));
        configure(List.of(policy("tagged", "example.org", Map.of("allowedHeaders", List.of("X-Scanner-Result"))),
                policy("observed", "other.org", Map.of("mode", "observe"))));
        assertTrue(processor((stage, request) -> tagged(request)).process(connection, null));
        assertEquals("", connection.getOutput());
        String message = new String(envelope.readMessageBytes(), StandardCharsets.US_ASCII);
        assertFalse(message.toLowerCase().contains("x-scanner-result"));
        assertTrue(message.startsWith("From: forged@example.net\r\nMessage-ID: <untrusted>\r\n\r\n"));
    }

    @Test
    void stripsForgedHeaders() throws Exception {
        configure(List.of(policy("standard", "*", Map.of("allowedHeaders", List.of("X-Scanner-Result")))));
        assertTrue(processor((stage, request) -> completed(request, "no_finding", "none"))
                .process(connection, null));
        assertEquals("From: forged@example.net\r\nMessage-ID: <untrusted>\r\n\r\nunchanged body\r\n",
                new String(envelope.readMessageBytes(), StandardCharsets.US_ASCII));
    }

    @Test
    void actionMappingOverridesScanner() throws Exception {
        configure(List.of(policy("standard", "*", Map.of("actions", Map.of("reject", "none"),
                "stages", List.of(Map.of("stage", "first"))))));
        assertTrue(processor((stage, request) -> completed(request, "malicious", "reject"))
                .process(connection, null));
        assertFalse(envelope.isBlackholed());
        assertEquals("none", envelope.getScanResults().getFirst().get("action"));
    }

    @Test
    void skipsOversizedAndUnmatched() throws Exception {
        configure(List.of(policy("standard", "*", Map.of())));
        Config.getServer().getMap().put("scanners", Map.of("enabled", true, "stages",
                List.of(Map.of("id", "first", "url", "https://scanner.example", "token", "synthetic", "maxMessageBytes", 1)),
                "policies", List.of(policy("standard", "*", Map.of("stages", List.of(Map.of("stage", "first")))))));
        ScannerStorageProcessor processor = processor((stage, request) -> {
            fail("Transport must not be invoked");
            return null;
        });
        assertFalse(processor.process(connection, null));
        Config.getServer().getMap().put("scanners", Map.of());
        assertTrue(processor.process(connection, null));
        configure(List.of(policy("standard", "unmatched.org", Map.of())));
        assertTrue(processor.process(connection, null));
    }

    private static ScannerStorageProcessor processor(JsonScannerTransport transport) {
        return new ScannerStorageProcessor(JsonScannerTransport.of(transport));
    }

    private void configure(List<Map<String, Object>> policies) {
        Config.getServer().getMap().put("scanners", Map.of("enabled", true, "stages", List.of(
                Map.of("id", "first", "url", "https://first.example", "token", "synthetic"),
                Map.of("id", "second", "url", "https://second.example", "token", "synthetic")), "policies", policies));
    }

    private Map<String, Object> policy(String id, String domain, Map<String, Object> overrides) {
        Map<String, Object> result = new HashMap<>(Map.of("id", id, "recipientDomains", List.of(domain),
                "stages", List.of(Map.of("stage", "first"), Map.of("stage", "second"))));
        result.putAll(overrides);
        return result;
    }

    private JsonObject tagged(JsonObject request) {
        JsonObject response = completed(request, "suspicious", "tag");
        response.getAsJsonObject("result").add("headers", new Gson().toJsonTree(List.of(
                Map.of("name", "X-Scanner-Result", "value", "verified"),
                Map.of("name", "Authentication-Results", "value", "forged"))));
        return response;
    }

    private static JsonObject completed(JsonObject request, String verdict, String recommendation) {
        return new Gson().toJsonTree(Map.of("request_id", request.get("request_id").getAsString(),
                "state", "completed", "expires_at", Instant.now().getEpochSecond() + 7200,
                "result", Map.of("verdict", verdict, "recommendation", recommendation))).getAsJsonObject();
    }
}
