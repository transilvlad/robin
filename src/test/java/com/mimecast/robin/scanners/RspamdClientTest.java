package com.mimecast.robin.scanners;

import com.google.gson.JsonObject;
import com.mimecast.robin.http.SpreadDns;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.abort;

/**
 * Unit tests for RspamdClient.
 * <p>
 * These tests use MockWebServer to simulate Rspamd API responses without requiring
 * a real Rspamd installation. The mock server responds to HTTP requests with predefined
 * JSON responses representing various spam/ham detection scenarios.
 */
class RspamdClientTest {

    private static final String SPAM_CONTENT = "This is a spam message with viagra and lottery keywords";
    private static final String HAM_CONTENT = "This is a legitimate email from a colleague";
    private static final String CUSTOM_HOST = "localhost";

    private MockWebServer mockWebServer;
    private RspamdClient client;
    private File cleanFile;
    private File spamFile;

    @BeforeEach
    void setUp() throws IOException {
        // Start the mock web server
        mockWebServer = new MockWebServer();
        mockWebServer.start();

        // Initialize client pointing to the mock server
        int port = mockWebServer.getPort();
        client = new RspamdClient(CUSTOM_HOST, port);

        // Create test files
        cleanFile = File.createTempFile("rspamd-test-clean-", ".txt");
        Files.writeString(cleanFile.toPath(), HAM_CONTENT);

        spamFile = File.createTempFile("rspamd-test-spam-", ".txt");
        Files.writeString(spamFile.toPath(), SPAM_CONTENT);
    }

    @AfterEach
    void tearDown() throws IOException {
        // Shutdown the mock server
        mockWebServer.shutdown();

        // Clean up test files
        if (cleanFile != null) Files.deleteIfExists(cleanFile.toPath());
        if (spamFile != null) Files.deleteIfExists(spamFile.toPath());
    }

    @Test
    void testConstructorWithDefaultValues() {
        RspamdClient defaultClient = new RspamdClient();
        assertNotNull(defaultClient);
    }

    @Test
    void scanFlagsDisableVerificationWithoutDisablingTheDkimSigner() throws Exception {
        mockWebServer.enqueue(new MockResponse().setBody(createScanResponse(false, 0)));
        client.setSpfScanEnabled(false).setDkimScanEnabled(false).setDmarcScanEnabled(false)
                .scanBytes(HAM_CONTENT.getBytes(StandardCharsets.UTF_8));
        RecordedRequest request = mockWebServer.takeRequest();
        assertEquals("{\"groups_disabled\":[\"spf\",\"dmarc\"],\"symbols_disabled\":[\"DKIM_CHECK\"]}",
                request.getHeader("Settings"));
        assertEquals("milter", request.getHeader("Flags"));
    }

    @Test
    void dkimVerificationCanBeDisabledIndependentlyAndDefaultsSendNoOverrides() throws Exception {
        mockWebServer.enqueue(new MockResponse().setBody(createScanResponse(false, 0)));
        client.setDkimScanEnabled(false).scanBytes(HAM_CONTENT.getBytes(StandardCharsets.UTF_8));
        assertEquals("{\"symbols_disabled\":[\"DKIM_CHECK\"]}",
                mockWebServer.takeRequest().getHeader("Settings"));
        mockWebServer.enqueue(new MockResponse().setBody(createScanResponse(false, 0)));
        client.setDkimScanEnabled(true).scanBytes(HAM_CONTENT.getBytes(StandardCharsets.UTF_8));
        assertNull(mockWebServer.takeRequest().getHeader("Settings"));
    }

    @Test
    void scanSendsInternationalizedSmtpContextAsUtf8() throws Exception {
        mockWebServer.enqueue(new MockResponse().setBody(createScanResponse(false, 0)));
        client.setSmtpContext("192.0.2.1", "mx.exemple.fr", "mx.exemple.fr", "jos\u00e9@exemple.fr",
                        "andr\u00e9@d\u00f6main.example")
                .setAuthenticatedUser("jos\u00e9")
                .scanBytes(HAM_CONTENT.getBytes(StandardCharsets.UTF_8));
        RecordedRequest request = mockWebServer.takeRequest();
        assertEquals("jos\u00e9@exemple.fr", request.getHeader("From"));
        assertEquals("andr\u00e9@d\u00f6main.example", request.getHeader("RCPT"));
        assertEquals("jos\u00e9", request.getHeader("User"));
    }

    @Test
    void scanLeavesOutContextValuesWithLineBreaks() throws Exception {
        mockWebServer.enqueue(new MockResponse().setBody(createScanResponse(false, 0)));
        client.setSmtpContext("192.0.2.1", "mx\r\nInjected: yes", null, "a@example.com", null)
                .scanBytes(HAM_CONTENT.getBytes(StandardCharsets.UTF_8));
        RecordedRequest request = mockWebServer.takeRequest();
        assertNull(request.getHeader("Helo"));
        assertNull(request.getHeader("Injected"));
        assertEquals("a@example.com", request.getHeader("From"));
    }

    @Test
    void testConstructorWithCustomValues() {
        RspamdClient customClient = new RspamdClient(CUSTOM_HOST, 11333);
        assertNotNull(customClient);
    }

    @Test
    void testPingWithServerAvailable() {
        mockWebServer.enqueue(new MockResponse()
                .setStatus("HTTP/1.1 200 OK")
                .setBody("pong"));

        boolean result = client.ping();
        assertTrue(result, "Rspamd server should be available");
    }

    @Test
    void testPingWithServerUnavailable() throws IOException {
        mockWebServer.shutdown();
        RspamdClient unavailableClient = new RspamdClient("non-existent-host", 9999);
        boolean result = unavailableClient.ping();
        assertFalse(result, "Rspamd server should not be available with invalid host/port");
    }

    @Test
    void testGetInfoWithServerAvailable() {
        String infoResponse = "{\"version\":\"2.1\",\"hostname\":\"test-host\"}";
        mockWebServer.enqueue(new MockResponse()
                .setStatus("HTTP/1.1 200 OK")
                .setBody(infoResponse)
                .addHeader("Content-Type", "application/json"));

        var info = client.getInfo();
        assertTrue(info.isPresent(), "Info should be available when server is running");
        assertTrue(info.get().has("version"), "Info should contain version");
    }

    @Test
    void testGetInfoWithServerUnavailable() throws IOException {
        mockWebServer.shutdown();
        RspamdClient unavailableClient = new RspamdClient("non-existent-host", 9999);
        var info = unavailableClient.getInfo();
        assertFalse(info.isPresent(), "Info should not be available with invalid host/port");
    }

    @Test
    void testScanCleanFile() throws IOException {
        String cleanResponse = createScanResponse(false, 1.5, "BAYES_HAM");
        mockWebServer.enqueue(new MockResponse()
                .setStatus("HTTP/1.1 200 OK")
                .setBody(cleanResponse)
                .addHeader("Content-Type", "application/json"));

        Map<String, Object> result = client.scanFile(cleanFile);
        assertNotNull(result, "Scan result should not be null");
        assertFalse(result.isEmpty(), "Scan result should contain data");
        assertFalse((Boolean) result.get("spam"), "Clean file should not be marked as spam");
    }

    @Test
    void testScanSpamFile() throws IOException {
        String spamResponse = createScanResponse(true, 15.5, "SPAM_SIGNAL");
        mockWebServer.enqueue(new MockResponse()
                .setStatus("HTTP/1.1 200 OK")
                .setBody(spamResponse)
                .addHeader("Content-Type", "application/json"));

        Map<String, Object> result = client.scanFile(spamFile);
        assertNotNull(result, "Scan result should not be null");
        assertFalse(result.isEmpty(), "Scan result should contain data");
        assertTrue((Boolean) result.get("spam"), "Spam file should be marked as spam");
    }

    @Test
    void testScanCleanBytes() {
        String cleanResponse = createScanResponse(false, 1.5, "BAYES_HAM");
        mockWebServer.enqueue(new MockResponse()
                .setStatus("HTTP/1.1 200 OK")
                .setBody(cleanResponse)
                .addHeader("Content-Type", "application/json"));

        Map<String, Object> result = client.scanBytes(HAM_CONTENT.getBytes(StandardCharsets.UTF_8));
        assertNotNull(result, "Scan result should not be null");
        assertFalse((Boolean) result.get("spam"), "Clean content should not be marked as spam");
    }

    @Test
    void testScanSpamBytes() {
        String spamResponse = createScanResponse(true, 15.5, "SPAM_SIGNAL");
        mockWebServer.enqueue(new MockResponse()
                .setStatus("HTTP/1.1 200 OK")
                .setBody(spamResponse)
                .addHeader("Content-Type", "application/json"));

        Map<String, Object> result = client.scanBytes(SPAM_CONTENT.getBytes(StandardCharsets.UTF_8));
        assertNotNull(result, "Scan result should not be null");
        assertTrue((Boolean) result.get("spam"), "Spam content should be marked as spam");
    }

    @Test
    void testScanCleanStream() {
        String cleanResponse = createScanResponse(false, 1.5, "BAYES_HAM");
        mockWebServer.enqueue(new MockResponse()
                .setStatus("HTTP/1.1 200 OK")
                .setBody(cleanResponse)
                .addHeader("Content-Type", "application/json"));

        InputStream inputStream = new ByteArrayInputStream(HAM_CONTENT.getBytes(StandardCharsets.UTF_8));
        Map<String, Object> result = client.scanStream(inputStream);
        assertNotNull(result, "Scan result should not be null");
        assertFalse((Boolean) result.get("spam"), "Clean stream should not be marked as spam");
    }

    @Test
    void testScanSpamStream() {
        String spamResponse = createScanResponse(true, 15.5, "SPAM_SIGNAL");
        mockWebServer.enqueue(new MockResponse()
                .setStatus("HTTP/1.1 200 OK")
                .setBody(spamResponse)
                .addHeader("Content-Type", "application/json"));

        InputStream inputStream = new ByteArrayInputStream(SPAM_CONTENT.getBytes(StandardCharsets.UTF_8));
        Map<String, Object> result = client.scanStream(inputStream);
        assertNotNull(result, "Scan result should not be null");
        assertTrue((Boolean) result.get("spam"), "Spam stream should be marked as spam");
    }

    @Test
    void testIsSpamWithCleanContent() {
        String cleanResponse = createScanResponse(false, 1.5, "BAYES_HAM");
        mockWebServer.enqueue(new MockResponse()
                .setStatus("HTTP/1.1 200 OK")
                .setBody(cleanResponse)
                .addHeader("Content-Type", "application/json"));

        boolean isSpam = client.isSpam(HAM_CONTENT.getBytes(StandardCharsets.UTF_8));
        assertFalse(isSpam, "Clean content should not be detected as spam");
    }

    @Test
    void testIsSpamWithSpamContent() {
        String spamResponse = createScanResponse(true, 15.5, "SPAM_SIGNAL");
        mockWebServer.enqueue(new MockResponse()
                .setStatus("HTTP/1.1 200 OK")
                .setBody(spamResponse)
                .addHeader("Content-Type", "application/json"));

        boolean isSpam = client.isSpam(SPAM_CONTENT.getBytes(StandardCharsets.UTF_8));
        assertTrue(isSpam, "Spam content should be detected as spam");
    }

    @Test
    void testIsSpamWithFile() throws IOException {
        String cleanResponse = createScanResponse(false, 1.5, "BAYES_HAM");
        mockWebServer.enqueue(new MockResponse()
                .setStatus("HTTP/1.1 200 OK")
                .setBody(cleanResponse)
                .addHeader("Content-Type", "application/json"));

        boolean isSpam = client.isSpam(cleanFile);
        assertFalse(isSpam, "Clean file should not be detected as spam");
    }

    @Test
    void testGetScore() {
        String response = createScanResponse(true, 25.5, "SPAM_SIGNAL");
        mockWebServer.enqueue(new MockResponse()
                .setStatus("HTTP/1.1 200 OK")
                .setBody(response)
                .addHeader("Content-Type", "application/json"));

        client.scanBytes(SPAM_CONTENT.getBytes(StandardCharsets.UTF_8));
        double score = client.getScore();
        assertEquals(25.5, score, "Score should match the scanned result");
    }

    @Test
    void testGetSymbols() {
        String response = createScanResponse(true, 15.5, "SPAM_SIGNAL", "BAYES_SPAM");
        mockWebServer.enqueue(new MockResponse()
                .setStatus("HTTP/1.1 200 OK")
                .setBody(response)
                .addHeader("Content-Type", "application/json"));

        client.scanBytes(SPAM_CONTENT.getBytes(StandardCharsets.UTF_8));
        Map<String, Object> symbols = client.getSymbols();
        assertFalse(symbols.isEmpty(), "Symbols should not be empty");
        assertTrue(symbols.containsKey("SPAM_SIGNAL"), "Symbols should contain SPAM_SIGNAL");
    }

    @Test
    void testGetLastScanResult() {
        String response = createScanResponse(false, 1.5, "BAYES_HAM");
        mockWebServer.enqueue(new MockResponse()
                .setStatus("HTTP/1.1 200 OK")
                .setBody(response)
                .addHeader("Content-Type", "application/json"));

        client.scanBytes(HAM_CONTENT.getBytes(StandardCharsets.UTF_8));
        Map<String, Object> lastResult = client.getLastScanResult();
        assertNotNull(lastResult, "Last scan result should not be null");
        assertFalse(lastResult.isEmpty(), "Last scan result should contain data");
    }

    @Test
    void testScanResponseError() {
        mockWebServer.enqueue(new MockResponse()
                .setStatus("HTTP/1.1 500 Internal Server Error"));

        assertThrows(UncheckedIOException.class,
                () -> client.scanBytes(HAM_CONTENT.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void invalidResponsesDoNotBecomeCleanScans() {
        for (String body : new String[]{"", "null", "[]", "{}", "not-json",
                "{\"score\":\"clean\"}", "{\"score\":1e999}", "{\"score\":0,\"error\":\"unavailable\"}"}) {
            mockWebServer.enqueue(new MockResponse().setBody(body));
            assertThrows(UncheckedIOException.class, () -> client.scanBytes(HAM_CONTENT.getBytes(StandardCharsets.UTF_8)));
            assertTrue(client.getLastScanResult().isEmpty());
        }
    }

    @Test
    void failedScanClearsPreviousResult() {
        mockWebServer.enqueue(new MockResponse().setBody(createScanResponse(true, 15.5, "SPAM_SIGNAL")));
        client.scanBytes(SPAM_CONTENT.getBytes(StandardCharsets.UTF_8));
        mockWebServer.enqueue(new MockResponse().setResponseCode(503));
        assertThrows(UncheckedIOException.class, () -> client.scanBytes(HAM_CONTENT.getBytes(StandardCharsets.UTF_8)));
        assertTrue(client.getLastScanResult().isEmpty());
        assertEquals(0.0, client.getScore());
    }

    @Test
    void scanTimeoutIsBounded() {
        RspamdClient bounded = new RspamdClient(CUSTOM_HOST, mockWebServer.getPort(), 1);
        mockWebServer.enqueue(new MockResponse().setBody(createScanResponse(false, 1.5))
                .setBodyDelay(3, java.util.concurrent.TimeUnit.SECONDS));
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(3), () ->
                assertThrows(UncheckedIOException.class, () -> bounded.scanBytes(HAM_CONTENT.getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    void unreadableStreamFailsExplicitly() {
        InputStream broken = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("test read failure");
            }
        };
        assertThrows(UncheckedIOException.class, () -> client.scanStream(broken));
    }

    @Test
    void testScanNonExistentFile() {
        File nonExistentFile = new File("non-existent-file.txt");
        assertThrows(IOException.class, () -> client.scanFile(nonExistentFile));
    }

    @Test
    void testMultipleScanRequests() {
        // Enqueue multiple responses
        mockWebServer.enqueue(new MockResponse()
                .setStatus("HTTP/1.1 200 OK")
                .setBody(createScanResponse(false, 1.5, "BAYES_HAM"))
                .addHeader("Content-Type", "application/json"));

        mockWebServer.enqueue(new MockResponse()
                .setStatus("HTTP/1.1 200 OK")
                .setBody(createScanResponse(true, 15.5, "SPAM_SIGNAL"))
                .addHeader("Content-Type", "application/json"));

        // First scan
        Map<String, Object> result1 = client.scanBytes(HAM_CONTENT.getBytes(StandardCharsets.UTF_8));
        assertFalse((Boolean) result1.get("spam"), "First scan should be clean");

        // Second scan
        Map<String, Object> result2 = client.scanBytes(SPAM_CONTENT.getBytes(StandardCharsets.UTF_8));
        assertTrue((Boolean) result2.get("spam"), "Second scan should be spam");
    }

    @Test
    void testSignReturnsSignatureWhenPresent() throws IOException, InterruptedException {
        String milterResponse = createSignResponse("v=1; a=rsa-sha256; d=example.com; s=default; b=abc123");
        mockWebServer.enqueue(new MockResponse()
                .setStatus("HTTP/1.1 200 OK")
                .setBody(milterResponse)
                .addHeader("Content-Type", "application/json"));

        Optional<String> result = client.sign(cleanFile, "example.com", "default", "FAKEBASE64KEY");

        assertTrue(result.isPresent(), "Sign should return a value when Rspamd returns a DKIM-Signature");
        assertEquals("v=1; a=rsa-sha256; d=example.com; s=default; b=abc123", result.get());
    }

    @Test
    void testSignSendsCorrectHeaders() throws IOException, InterruptedException {
        String milterResponse = createSignResponse("v=1; a=rsa-sha256; d=example.com; s=default; b=abc123");
        mockWebServer.enqueue(new MockResponse()
                .setStatus("HTTP/1.1 200 OK")
                .setBody(milterResponse)
                .addHeader("Content-Type", "application/json"));

        client.sign(cleanFile, "example.com", "default", "FAKEBASE64KEY");

        RecordedRequest request = mockWebServer.takeRequest();
        assertEquals("Yes", request.getHeader("PerformDkimSign"), "PerformDkimSign header must be 'Yes'");
        assertEquals("example.com", request.getHeader("DkimDomain"), "DkimDomain header must match");
        assertEquals("default", request.getHeader("DkimSelector"), "DkimSelector header must match");
        assertEquals("FAKEBASE64KEY", request.getHeader("DkimPrivateKey"), "DkimPrivateKey header must match");
    }

    @Test
    void testSignReturnsEmptyWhenMilterAbsent() throws IOException {
        mockWebServer.enqueue(new MockResponse()
                .setStatus("HTTP/1.1 200 OK")
                .setBody(createScanResponse(false, 1.5, "BAYES_HAM"))
                .addHeader("Content-Type", "application/json"));

        Optional<String> result = client.sign(cleanFile, "example.com", "default", "FAKEBASE64KEY");
        assertFalse(result.isPresent(), "Sign should return empty when no DKIM-Signature in milter response");
    }

    @Test
    void testSignFailsOnServerError() {
        mockWebServer.enqueue(new MockResponse().setStatus("HTTP/1.1 500 Internal Server Error"));

        IOException failure = assertThrows(IOException.class,
                () -> client.sign(cleanFile, "example.com", "default", "FAKEBASE64KEY"));
        assertTrue(failure.getMessage().contains("HTTP 500"), failure.getMessage());
    }

    @Test
    void testSignFailsOnReplyThatIsNotJson() {
        mockWebServer.enqueue(new MockResponse().setStatus("HTTP/1.1 200 OK").setBody("<html>busy</html>"));
        assertThrows(IOException.class, () -> client.sign(cleanFile, "example.com", "default", "FAKEBASE64KEY"));

        mockWebServer.enqueue(new MockResponse().setStatus("HTTP/1.1 200 OK").setBody(""));
        assertThrows(IOException.class, () -> client.sign(cleanFile, "example.com", "default", "FAKEBASE64KEY"));
    }

    @Test
    void testSignReturnsEmptyWhenRspamdDeclinesTheKey() throws IOException {
        // What Rspamd answers a key it cannot sign with.
        mockWebServer.enqueue(new MockResponse()
                .setStatus("HTTP/1.1 200 OK")
                .setBody("{\"milter\":{\"add_headers\":{\"DKIM-Signature\":[]},\"remove_headers\":{\"X-Spam\":0}}}")
                .addHeader("Content-Type", "application/json"));

        assertFalse(client.sign(cleanFile, "example.com", "default", "FAKEBASE64KEY").isPresent());
    }

    /**
     * Helper method to create a mock Rspamd response containing a DKIM-Signature milter header.
     *
     * @param sigValue The DKIM-Signature header value
     * @return JSON string representing a response with milter add_headers
     */
    private String createSignResponse(String sigValue) {
        JsonObject dkimEntry = new JsonObject();
        dkimEntry.addProperty("value", sigValue);
        dkimEntry.addProperty("order", 1);

        JsonObject addHeaders = new JsonObject();
        addHeaders.add("DKIM-Signature", dkimEntry);

        JsonObject milter = new JsonObject();
        milter.add("add_headers", addHeaders);

        JsonObject response = new JsonObject();
        response.addProperty("spam", false);
        response.addProperty("score", 1.5);
        response.addProperty("required_score", 7.0);
        response.add("milter", milter);
        return response.toString();
    }

    /**
     * Helper method to create a mock Rspamd scan response.
     *
     * @param isSpam  Whether the content is spam
     * @param score   The spam score
     * @param symbols The detected symbols (rules)
     * @return JSON string representing the scan response
     */
    private String createScanResponse(boolean isSpam, double score, String... symbols) {
        JsonObject response = new JsonObject();
        response.addProperty("spam", isSpam);
        response.addProperty("score", score);
        response.addProperty("required_score", 7.0);

        JsonObject symbolsObj = new JsonObject();
        for (String symbol : symbols) {
            symbolsObj.addProperty(symbol, 5.0);
        }
        response.add("symbols", symbolsObj);

        return response.toString();
    }
    @Test
    void sendsQueueIdHeader() throws Exception {
        mockWebServer.enqueue(new MockResponse().setBody(createScanResponse(false, 0)));
        client.setQueueId("robin-generated-123")
                .setEmailDirection(com.mimecast.robin.smtp.session.EmailDirection.OUTBOUND)
                .setAuthenticatedUser("employee@tenant.test")
                .scanBytes(("Message-ID: <attacker-controlled@external.test>\r\n"
                        + "User: forged@external.test\r\n\r\nBody").getBytes(StandardCharsets.UTF_8));
        RecordedRequest request = mockWebServer.takeRequest();
        assertEquals("robin-generated-123", request.getHeader("Queue-Id"));
        assertEquals("employee@tenant.test", request.getHeader("User"));
        assertEquals("outbound", request.getHeader("MTA-Tag"));
        assertThrows(IllegalArgumentException.class, () -> client.setQueueId("bad\r\nUser: forged"));
    }


    @Test
    void scansSpreadAcrossTheAddressesOfTheHostAndSkipOneThatIsDown() throws Exception {
        try (MockWebServer first = new MockWebServer(); MockWebServer second = new MockWebServer()) {
            InetAddress v4 = InetAddress.getByName("127.0.0.1");
            InetAddress v6 = InetAddress.getByName("::1");
            start(first, v4, 0);
            start(second, v6, first.getPort());
            for (int i = 0; i < 6; i++) {
                // Each scan opens a new connection, so each resolves the name again.
                first.enqueue(new MockResponse().setBody("{\"score\": 1.0}").setHeader("Connection", "close"));
                second.enqueue(new MockResponse().setBody("{\"score\": 1.0}").setHeader("Connection", "close"));
            }
            RspamdClient pool = new RspamdClient("rspamd-pool", first.getPort(), 5,
                    new SpreadDns(host -> List.of(v4, v6)));

            for (int i = 0; i < 4; i++) {
                pool.scanBytes(HAM_CONTENT.getBytes(StandardCharsets.UTF_8));
            }
            assertEquals(2, first.getRequestCount(), "Scans alternate between the two daemons");
            assertEquals(2, second.getRequestCount(), "Scans alternate between the two daemons");

            second.shutdown();
            assertTimeoutPreemptively(java.time.Duration.ofSeconds(5), () -> {
                for (int i = 0; i < 2; i++) {
                    assertEquals(1.0, pool.scanBytes(HAM_CONTENT.getBytes(StandardCharsets.UTF_8)).get("score"));
                }
            });
            assertEquals(4, first.getRequestCount(), "The daemon that is up takes every scan");
        }
    }

    @Test
    void aDaemonThatStopsAnsweringIsTriedLastWhileTheOtherAnswers() throws Exception {
        try (MockWebServer answering = new MockWebServer(); MockWebServer hung = new MockWebServer()) {
            InetAddress v4 = InetAddress.getByName("127.0.0.1");
            InetAddress v6 = InetAddress.getByName("::1");
            start(answering, v4, 0);
            start(hung, v6, answering.getPort());
            for (int i = 0; i < 6; i++) {
                answering.enqueue(new MockResponse().setBody("{\"score\": 1.0}").setHeader("Connection", "close"));
            }
            // Answers once on a connection that is kept, then reads scans but never answers them.
            hung.enqueue(new MockResponse().setBody("{\"score\": 1.0}"));
            for (int i = 0; i < 5; i++) {
                hung.enqueue(new MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE));
            }
            RspamdClient pool = new RspamdClient("rspamd-pool", answering.getPort(), 1,
                    new SpreadDns(host -> List.of(v4, v6)));

            pool.scanBytes(HAM_CONTENT.getBytes(StandardCharsets.UTF_8));
            pool.scanBytes(HAM_CONTENT.getBytes(StandardCharsets.UTF_8));
            assertThrows(UncheckedIOException.class, () -> pool.scanBytes(HAM_CONTENT.getBytes(StandardCharsets.UTF_8)),
                    "The next scan on the kept connection times out");

            assertTimeoutPreemptively(java.time.Duration.ofSeconds(5), () -> {
                for (int i = 0; i < 4; i++) {
                    assertEquals(1.0, pool.scanBytes(HAM_CONTENT.getBytes(StandardCharsets.UTF_8)).get("score"));
                }
            });
            assertEquals(5, answering.getRequestCount(), "New connections go to the daemon that answers");
            assertEquals(2, hung.getRequestCount());
        }
    }

    @Test
    void idleConnectionsToADaemonThatStopsAnsweringAreNotReusedAfterAScanTimesOut() throws Exception {
        try (MockWebServer answering = new MockWebServer(); MockWebServer hung = new MockWebServer()) {
            InetAddress first = InetAddress.getByName("127.0.0.1");
            InetAddress second = InetAddress.getByName("::1");
            start(answering, first, 0);
            start(hung, second, answering.getPort());
            java.util.concurrent.atomic.AtomicReference<List<InetAddress>> addresses =
                    new java.util.concurrent.atomic.AtomicReference<>(List.of(second));
            RspamdClient pool = new RspamdClient("rspamd-pool", answering.getPort(), 1,
                    new SpreadDns(host -> addresses.get()));

            // Two scans at once leave two kept connections to the daemon that then stops answering.
            for (int i = 0; i < 2; i++) {
                hung.enqueue(new MockResponse().setBody("{\"score\": 1.0}")
                        .setBodyDelay(300, java.util.concurrent.TimeUnit.MILLISECONDS));
            }
            var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
            try {
                var scans = List.of(
                        executor.submit(() -> pool.scanBytes(HAM_CONTENT.getBytes(StandardCharsets.UTF_8))),
                        executor.submit(() -> pool.scanBytes(HAM_CONTENT.getBytes(StandardCharsets.UTF_8))));
                for (var scan : scans) {
                    scan.get();
                }
            } finally {
                executor.shutdownNow();
            }
            assertEquals(0, hung.takeRequest().getSequenceNumber());
            assertEquals(0, hung.takeRequest().getSequenceNumber(), "Each scan had a connection of its own");

            for (int i = 0; i < 2; i++) {
                hung.enqueue(new MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE));
            }
            answering.enqueue(new MockResponse().setBody("{\"score\": 1.0}"));
            addresses.set(List.of(first, second));

            assertThrows(UncheckedIOException.class, () -> pool.scanBytes(HAM_CONTENT.getBytes(StandardCharsets.UTF_8)),
                    "The next scan on a kept connection times out");
            assertEquals(1.0, pool.scanBytes(HAM_CONTENT.getBytes(StandardCharsets.UTF_8)).get("score"),
                    "The scan after it does not wait on the other kept connection");
            assertEquals(3, hung.getRequestCount());
            assertEquals(1, answering.getRequestCount());
        }
    }

    /**
     * Starts a daemon at an address, as one host name fronts several, or skips the test where the address is
     * not there.
     *
     * @param server  Daemon.
     * @param address Address to listen at.
     * @param port    Port, or 0 for a free one.
     */
    private static void start(MockWebServer server, InetAddress address, int port) {
        try {
            server.start(address, port);
        } catch (IOException e) {
            abort("Needs the IPv4 and IPv6 loopback addresses");
        }
    }
}
