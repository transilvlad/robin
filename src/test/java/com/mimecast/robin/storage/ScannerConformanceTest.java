package com.mimecast.robin.storage;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.mimecast.robin.config.ConfigLoader;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.scanners.ScannerFixture;
import com.mimecast.robin.scanners.ScannerProtocol;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.connection.ConnectionMock;
import com.mimecast.robin.smtp.session.EmailDirection;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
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
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/** Policy-to-wire conformance against a fictional provider, including verified HTTPS. */
@Isolated
class ScannerConformanceTest {
    private static final Gson GSON = new Gson();
    private static final byte[] MIME = ("From: forged@example.net\r\nX-Scanner-Result: forged\r\n"
            + "\r\nfictional message\r\n").getBytes(StandardCharsets.US_ASCII);
    @TempDir
    Path directory;
    private ScannerFixture fixture;
    private ConnectionMock connection;
    private MessageEnvelope envelope;
    private Function<JsonObject, MockResponse> response;

    @BeforeEach
    void start() throws Exception {
        Files.writeString(directory.resolve("server.json5"), "{}");
        Config.initServer(directory.resolve("server.json5").toString());
        connection = new ConnectionMock(new StringBuilder());
        connection.getSession().setDirection(EmailDirection.INBOUND).setAuth(false).setFriendAddr("192.0.2.1");
        envelope = new MessageEnvelope().setMail("sender@example.net")
                .setRcpts(List.of("alice@example.org", "bob@other.test"))
                .setBytes(MIME).setFile(directory.resolve("message.eml").toString());
        connection.getSession().addEnvelope(envelope);
        fixture = new ScannerFixture(directory);
        response = request -> completed(request, "no_finding", "none");
        fixture.server().setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                if (!"Bearer fictional-test-token".equals(request.getHeader("Authorization"))) {
                    return new MockResponse().setResponseCode(401);
                }
                if (!"POST".equals(request.getMethod()) || !"/provider/v1/scan".equals(request.getPath())) {
                    return new MockResponse().setResponseCode(404);
                }
                try {
                    return response.apply(ScannerProtocol.parse(request.getBody().readUtf8()));
                } catch (java.io.IOException e) {
                    return new MockResponse().setResponseCode(400);
                }
            }
        });
        configure("enforce", "defer", "defer", "fictional-test-token", 5);
    }

    @AfterEach
    void stop() throws Exception {
        try {
            if (fixture != null) fixture.close();
        } finally {
            if (envelope != null && envelope.getMessageSource() != null) envelope.getMessageSource().release();
            ConfigLoader.load("src/test/resources/cfg/");
        }
    }

    @Test
    void sendsOriginalMimeAndOnlyScopedRecipients() throws Exception {
        assertTrue(process());
        RecordedRequest wire = fixture.server().takeRequest(2, TimeUnit.SECONDS);
        assertNotNull(wire);
        JsonObject request = ScannerProtocol.parse(wire.getBody().readUtf8());
        assertArrayEquals(MIME, Base64.getDecoder().decode(
                request.getAsJsonObject("message").get("mime_base64").getAsString()));
        assertEquals(GSON.toJsonTree(List.of("alice@example.org")),
                request.getAsJsonObject("envelope").get("recipients"));
        assertEquals("sender@example.net", request.getAsJsonObject("envelope").get("mail_from").getAsString());
        assertEquals("no_finding", result().get("verdict"));
        assertFalse(new String(envelope.readMessageBytes(), StandardCharsets.US_ASCII).contains("X-Scanner-Result"));
    }

    @ParameterizedTest
    @CsvSource({"enforce,reject,false,550", "enforce,defer,false,451", "observe,reject,true,none"})
    void robinOwnsTheDeliveryDecision(String mode, String action, boolean accepted, String smtp) throws Exception {
        configure(mode, "defer", "defer", "fictional-test-token", 5);
        response = request -> completed(request, "malicious", action);
        assertEquals(accepted, process());
        if (accepted) {
            assertEquals("", connection.getOutput());
            assertEquals("none", record().get("action"));
            assertArrayEquals(MIME, envelope.readMessageBytes());
        } else {
            assertTrue(connection.getOutput().contains(smtp));
        }
    }

    @ParameterizedTest
    @CsvSource({"overload,continue,true,continued_without_verdict", "overload,defer,false,deferred",
            "malformed,reject,false,rejected", "timeout,defer,false,deferred", "auth,defer,false,deferred"})
    void failuresAreNeverCleanVerdicts(String kind, String onFailure, boolean accepted, String handling) throws Exception {
        configure("enforce", onFailure, "defer", kind.equals("auth") ? "wrong-token" : "fictional-test-token", 1);
        response = request -> switch (kind) {
            case "overload" -> new MockResponse().setResponseCode(429).setBody("private upstream details");
            case "malformed" -> ScannerFixture.json("{broken");
            case "timeout" -> new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE);
            default -> completed(request, "no_finding", "none");
        };
        assertEquals(accepted, process());
        assertEquals("failed", record().get("state"));
        assertEquals(handling, record().get("handling"));
        assertFalse(record().containsKey("result"));
        if (kind.equals("overload")) {
            assertEquals(429, ((Map<?, ?>) record().get("error")).get("http_status"));
            assertEquals("scanner_overloaded", ((Map<?, ?>) record().get("error")).get("code"));
            assertFalse(record().toString().contains("private upstream details"));
        }
    }

    @ParameterizedTest
    @CsvSource({"enforce,continue,true,continued_inconclusive", "enforce,defer,false,deferred",
            "observe,defer,true,observe_only_without_verdict"})
    void inconclusiveRemainsDistinct(String mode, String onInconclusive, boolean accepted, String handling) throws Exception {
        configure(mode, "defer", onInconclusive, "fictional-test-token", 5);
        response = request -> completed(request, "inconclusive", "none");
        assertEquals(accepted, process());
        assertEquals("inconclusive", result().get("verdict"));
        assertEquals(handling, record().get("handling"));
    }

    @Test
    void appliesOnlyAllowedHeadersToMatchingRecipients() throws Exception {
        envelope.setRcpts(List.of("alice@example.org"));
        response = request -> {
            JsonObject body = GSON.fromJson(completed(request, "suspicious", "tag").getBody().readUtf8(), JsonObject.class);
            body.getAsJsonObject("result").add("headers", GSON.toJsonTree(List.of(
                    Map.of("name", "X-Scanner-Result", "value", "suspicious"),
                    Map.of("name", "Authentication-Results", "value", "forged"))));
            return ScannerFixture.json(body.toString());
        };
        assertTrue(process());
        String message = new String(envelope.readMessageBytes(), StandardCharsets.US_ASCII).toLowerCase();
        assertTrue(message.contains("x-scanner-result: suspicious"));
        assertFalse(message.contains("x-scanner-result: forged"));
        assertFalse(message.contains("authentication-results"));
    }

    @Test
    void defaultConfigurationDoesNotCallAnyProvider() throws Exception {
        Config.getServer().getMap().put("scanners", Map.of());
        assertTrue(process());
        assertEquals(0, fixture.server().getRequestCount());
        assertTrue(envelope.getScanResults().isEmpty());
        assertArrayEquals(MIME, envelope.readMessageBytes());
    }

    @Test
    void rejectsAResultForAnotherRequest() throws Exception {
        response = request -> {
            JsonObject body = GSON.fromJson(completed(request, "no_finding", "none").getBody().readUtf8(), JsonObject.class);
            body.addProperty("request_id", java.util.UUID.randomUUID().toString());
            return ScannerFixture.json(body.toString());
        };
        assertFalse(process());
        assertEquals("failed", record().get("state"));
        assertFalse(record().containsKey("result"));
        assertTrue(connection.getOutput().contains("451"));
    }

    private boolean process() throws Exception {
        return new ScannerStorageProcessor(fixture.transport()).process(connection, null);
    }

    private Map<String, Object> record() {
        return envelope.getScanResults().getFirst();
    }

    private Map<?, ?> result() {
        return (Map<?, ?>) record().get("result");
    }

    private void configure(String mode, String failure, String inconclusive, String token, int timeout) {
        Config.getServer().getMap().put("scanners", Map.of("enabled", true,
                "stages", List.of(Map.of("id", "external-check", "url", fixture.server().url("/provider").toString(),
                        "token", token, "timeoutSeconds", timeout)),
                "policies", List.of(Map.of("id", "inbound", "recipientDomains", List.of("example.org"),
                        "mode", mode, "onFailure", failure, "onInconclusive", inconclusive,
                        "allowedHeaders", List.of("X-Scanner-Result"),
                        "stages", List.of(Map.of("stage", "external-check"))))));
    }

    private static MockResponse completed(JsonObject request, String verdict, String action) {
        return ScannerFixture.json(GSON.toJson(Map.of("request_id", request.get("request_id").getAsString(),
                "state", "completed", "expires_at", Instant.now().getEpochSecond() + 7200,
                "result", Map.of("verdict", verdict, "recommendation", action))));
    }
}
