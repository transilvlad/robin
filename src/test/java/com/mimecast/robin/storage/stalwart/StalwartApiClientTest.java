package com.mimecast.robin.storage.stalwart;

import com.mimecast.robin.config.StalwartConfig;
import com.mimecast.robin.http.SpreadDns;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Foundation;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.security.DefaultTLSSocket;
import com.mimecast.robin.smtp.security.TestCertificate;
import com.mimecast.robin.smtp.session.Session;
import com.mimecast.robin.storage.StalwartDirectDelivery;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
class StalwartApiClientTest {
    @TempDir
    Path directory;
    private Map<String, Object> server;
    private Map<String, Object> original;
    private Map<String, Object> stalwart;
    private Map<String, Object> originalStalwart;

    @BeforeEach
    void setUp() throws Exception {
        Foundation.init("src/test/resources/cfg/");
        server = Config.getServer().getMap();
        stalwart = Config.getServer().getStalwart().getMap();
        original = new HashMap<>(server);
        originalStalwart = new HashMap<>(stalwart);
        DefaultTLSSocket.resetClientContext();
    }

    @AfterEach
    void tearDown() {
        StalwartApiClient.resetSharedForTest();
        server.clear();
        server.putAll(original);
        stalwart.clear();
        stalwart.putAll(originalStalwart);
        DefaultTLSSocket.resetClientContext();
    }

    @ParameterizedTest
    @CsvSource({
            // Certificate in the truststore, host, self-signed allowed, delivered.
            "true, localhost, false, true", "true, 127.0.0.1, false, false",
            "false, localhost, false, false", "false, 127.0.0.1, true, true"
    })
    void anHttpsStalwartMustPresentACertificateTheTruststoreTrustsForItsHostName(boolean trusted, String host,
            boolean allowSelfSigned, boolean delivered) throws Exception {
        TestCertificate certificate = new TestCertificate(directory);
        server.put("allowSelfSigned", allowSelfSigned);
        server.put("truststore", "");
        if (trusted) server.putAll(certificate.trustStore());
        try (MockWebServer endpoint = stalwart(certificate)) {
            StalwartApiClient client = new StalwartApiClient(config("https://" + host + ":" + endpoint.getPort(), "secret", "0"));

            if (delivered) {
                assertEquals(Map.of(), client.deliverToRecipients(new byte[0], List.of("user@example.com")));
            } else {
                assertThrows(javax.net.ssl.SSLException.class,
                        () -> client.deliverToRecipients(new byte[0], List.of("user@example.com")));
                assertEquals(0, endpoint.getRequestCount(), "No credentials are sent to a server that is not trusted");
            }
        }
    }

    @Test
    void aTruststoreThatCannotBeReadDefersTheMailUntilAReloadBringsOneThatCan() throws Exception {
        TestCertificate certificate = new TestCertificate(directory);
        server.put("allowSelfSigned", false);
        server.putAll(certificate.trustStore());
        server.put("truststore", directory.resolve("missing.p12").toString());
        try (MockWebServer endpoint = stalwart(certificate)) {
            stalwart.putAll(config("https://localhost:" + endpoint.getPort(), "secret", "0").getMap());
            StalwartDirectDelivery delivery = new StalwartDirectDelivery();
            Session session = new Session().addEnvelope(new MessageEnvelope().setMail("sender@example.com")
                    .addRcpt("user@example.com").setBytes("Subject: Test\r\n\r\nBody\r\n".getBytes(StandardCharsets.UTF_8)));

            assertFalse(delivery.deliver(session, 1, 0));
            String error = session.getSessionTransactionList().getEnvelopes().getFirst().getErrors().getFirst().getResponse();
            assertTrue(error.startsWith("451 4.4.0 Stalwart direct delivery failed: TLS trust configuration unavailable"), error);
            assertEquals(0, endpoint.getRequestCount());

            server.putAll(certificate.trustStore());
            DefaultTLSSocket.resetClientContext();
            assertTrue(delivery.deliver(session, 1, 0));

            // Trust that a later reload takes away ends too, though the settings of Stalwart are the same.
            server.put("truststore", "");
            DefaultTLSSocket.resetClientContext();
            assertFalse(delivery.deliver(session, 1, 0));
        }
    }

    @Test
    void anAnswerThatIsNotJmapIsATemporaryFailure() throws Exception {
        try (MockWebServer proxy = new MockWebServer()) {
            proxy.enqueue(new MockResponse().setBody("{ maintenance"));
            proxy.start();
            StalwartDirectDelivery delivery = new StalwartDirectDelivery(new StalwartApiClient(
                    config(proxy.url("/").toString(), "secret", "0")));
            Session session = new Session().addEnvelope(new MessageEnvelope().setMail("sender@example.com")
                    .addRcpt("user@example.com").setBytes("Subject: Test\r\n\r\nBody\r\n".getBytes(StandardCharsets.UTF_8)));

            assertFalse(delivery.deliver(session, 1, 0));
            var errors = session.getSessionTransactionList().getEnvelopes().getFirst().getErrors();
            assertTrue(errors.getFirst().getResponse().startsWith("451 4.4.0 "), errors.toString());
        }
    }

    /**
     * Starts a Stalwart with the certificate, that takes any message.
     */
    private static MockWebServer stalwart(TestCertificate certificate) throws Exception {
        MockWebServer stalwart = new MockWebServer();
        stalwart.useHttps(certificate.serverContext().getSocketFactory(), false);
        stalwart.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                return switch (request.getPath()) {
                    case "/jmap/session" -> json("{\"apiUrl\": \"/jmap/api\", \"uploadUrl\": \"/jmap/upload/{accountId}\"}");
                    case "/jmap/api" -> json(request.getBody().readUtf8().contains("Principal/query")
                            ? "{\"methodResponses\": [[\"Principal/query\", {\"ids\": [\"acc-1\"]}, \"q\"]]}"
                            : "{\"methodResponses\": [[\"Email/import\", {}, \"i\"]]}");
                    default -> json("{\"blobId\": \"blob-1\"}");
                };
            }
        });
        stalwart.start();
        return stalwart;
    }

    @Test
    void connectionsSpreadAcrossTheAddressesOfTheHost() throws Exception {
        server.put("truststore", "");
        for (boolean allowSelfSigned : new boolean[]{false, true}) {
            var http = new StalwartApiClient(new StalwartConfig(Map.of("baseUrl", "https://stalwart")), allowSelfSigned)
                    .httpClientForTest();
            assertInstanceOf(SpreadDns.class, http.dns());
            assertNotSame(okhttp3.EventListener.NONE, http.eventListenerFactory().create(http.newCall(
                    new okhttp3.Request.Builder().url("https://stalwart/").build())), "Timeouts reach the resolver");
        }
    }

    @Test
    void aRequestThatTimesOutClosesTheIdleConnectionsKeptToTheServers() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            // Two requests answered only once both arrived leave two kept connections to the server,
            // which then stops answering.
            CountDownLatch bothArrived = new CountDownLatch(2);
            AtomicInteger received = new AtomicInteger();
            server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                    if (received.incrementAndGet() > 2) {
                        return new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE);
                    }
                    bothArrived.countDown();
                    bothArrived.await(5, TimeUnit.SECONDS);
                    return new MockResponse().setBody("{}");
                }
            });
            server.start();
            OkHttpClient http = new StalwartApiClient(new StalwartConfig(Map.of(
                    "baseUrl", server.url("/").toString(), "readTimeoutSeconds", 1)), false).httpClientForTest();

            ExecutorService executor = Executors.newFixedThreadPool(2);
            try {
                List<Future<Object>> requests = new ArrayList<>();
                for (int i = 0; i < 2; i++) {
                    requests.add(executor.submit(() -> {
                        try (var response = http.newCall(new Request.Builder().url(server.url("/jmap/session")).build())
                                .execute()) {
                            return response.body().string();
                        }
                    }));
                }
                for (Future<Object> request : requests) {
                    request.get();
                }
            } finally {
                executor.shutdownNow();
            }
            assertEquals(2, http.connectionPool().idleConnectionCount());

            assertThrows(IOException.class, () ->
                    http.newCall(new Request.Builder().url(server.url("/jmap/session")).build()).execute().close(),
                    "A request on a kept connection times out");
            assertEquals(0, http.connectionPool().idleConnectionCount(), "The other kept connection is not reused");
        }
    }

    @Test
    void sharedClientRefreshesWhenConfigChanges() throws Exception {
        StalwartApiClient first = StalwartApiClient.shared(config("http://127.0.0.1:8080", "secret-one", "0"), false);
        StalwartApiClient second = StalwartApiClient.shared(config("http://127.0.0.1:8080", "secret-one", "0"), false);
        StalwartApiClient third = StalwartApiClient.shared(config("http://127.0.0.1:8080", "secret-two", "0"), false);

        assertSame(first, second);
        assertNotSame(first, third);
    }

    @Test
    void deliverUsesConfiguredInboxMailboxIdAndWarmCaches() throws Exception {
        AtomicInteger sessionRequests = new AtomicInteger();
        AtomicInteger principalQueries = new AtomicInteger();
        AtomicInteger mailboxQueries = new AtomicInteger();
        AtomicInteger uploads = new AtomicInteger();
        AtomicInteger imports = new AtomicInteger();

        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    String path = request.getPath();
                    if ("GET".equals(request.getMethod()) && "/jmap/session".equals(path)) {
                        sessionRequests.incrementAndGet();
                        return json("""
                                {
                                  "apiUrl": "/jmap/api",
                                  "uploadUrl": "/jmap/upload/{accountId}"
                                }
                                """);
                    }
                    if ("POST".equals(request.getMethod()) && "/jmap/api".equals(path)) {
                        String body = request.getBody().readUtf8();
                        if (body.contains("\"Principal/query\"")) {
                            principalQueries.incrementAndGet();
                            return json("""
                                    {
                                      "methodResponses": [
                                        ["Principal/query", {"ids": ["acc-1"]}, "principal-query"]
                                      ]
                                    }
                                    """);
                        }
                        if (body.contains("\"Mailbox/query\"")) {
                            mailboxQueries.incrementAndGet();
                            return json("""
                                    {
                                      "methodResponses": [
                                        ["Mailbox/query", {"ids": ["0"]}, "mailbox-query"]
                                      ]
                                    }
                                    """);
                        }
                        if (body.contains("\"Email/import\"")) {
                            imports.incrementAndGet();
                            return json("""
                                    {
                                      "methodResponses": [
                                        ["Email/import", {"created": {"import-1": {"id": "msg-1"}}}, "email-import"]
                                      ]
                                    }
                                    """);
                        }
                    }
                    if ("POST".equals(request.getMethod()) && "/jmap/upload/acc-1".equals(path)) {
                        uploads.incrementAndGet();
                        return json("{\"blobId\":\"blob-" + uploads.get() + "\"}");
                    }

                    return new MockResponse().setResponseCode(500);
                }
            });
            server.start();

            StalwartApiClient client = new StalwartApiClient(
                    config(server.url("/").toString(), "secret-one", "0"),
                    false
            );
            byte[] rawMessage = "From: sender@example.com\r\nTo: user01@example.com\r\nSubject: Test\r\n\r\nBody\r\n"
                    .getBytes(StandardCharsets.UTF_8);

            Map<String, String> firstFailures = client.deliverToRecipients(rawMessage, List.of("user01@example.com"));
            Map<String, String> secondFailures = client.deliverToRecipients(rawMessage, List.of("user01@example.com"));

            assertTrue(firstFailures.isEmpty());
            assertTrue(secondFailures.isEmpty());
            assertEquals(1, sessionRequests.get());
            assertEquals(1, principalQueries.get());
            assertEquals(0, mailboxQueries.get());
            assertEquals(2, uploads.get());
            assertEquals(2, imports.get());
        }
    }

    @Test
    void deliverQueriesInboxMailboxIdWhenNotConfigured() throws Exception {
        AtomicInteger sessionRequests = new AtomicInteger();
        AtomicInteger principalQueries = new AtomicInteger();
        AtomicInteger mailboxQueries = new AtomicInteger();
        AtomicInteger uploads = new AtomicInteger();
        AtomicInteger imports = new AtomicInteger();

        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    String path = request.getPath();
                    if ("GET".equals(request.getMethod()) && "/jmap/session".equals(path)) {
                        sessionRequests.incrementAndGet();
                        return json("""
                                {
                                  "apiUrl": "/jmap/api",
                                  "uploadUrl": "/jmap/upload/{accountId}"
                                }
                                """);
                    }
                    if ("POST".equals(request.getMethod()) && "/jmap/api".equals(path)) {
                        String body = request.getBody().readUtf8();
                        if (body.contains("\"Principal/query\"")) {
                            principalQueries.incrementAndGet();
                            return json("""
                                    {
                                      "methodResponses": [
                                        ["Principal/query", {"ids": ["acc-1"]}, "principal-query"]
                                      ]
                                    }
                                    """);
                        }
                        if (body.contains("\"Mailbox/query\"")) {
                            mailboxQueries.incrementAndGet();
                            return json("""
                                    {
                                      "methodResponses": [
                                        ["Mailbox/query", {"ids": ["mailbox-a"]}, "mailbox-query"]
                                      ]
                                    }
                                    """);
                        }
                        if (body.contains("\"Email/import\"")) {
                            imports.incrementAndGet();
                            assertTrue(body.contains("\"mailbox-a\""));
                            return json("""
                                    {
                                      "methodResponses": [
                                        ["Email/import", {"created": {"import-1": {"id": "msg-1"}}}, "email-import"]
                                      ]
                                    }
                                    """);
                        }
                    }
                    if ("POST".equals(request.getMethod()) && "/jmap/upload/acc-1".equals(path)) {
                        uploads.incrementAndGet();
                        return json("{\"blobId\":\"blob-" + uploads.get() + "\"}");
                    }

                    return new MockResponse().setResponseCode(500);
                }
            });
            server.start();

            StalwartApiClient client = new StalwartApiClient(
                    config(server.url("/").toString(), "secret-one", ""),
                    false
            );
            byte[] rawMessage = "From: sender@example.com\r\nTo: user01@example.com\r\nSubject: Test\r\n\r\nBody\r\n"
                    .getBytes(StandardCharsets.UTF_8);

            Map<String, String> firstFailures = client.deliverToRecipients(rawMessage, List.of("user01@example.com"));
            Map<String, String> secondFailures = client.deliverToRecipients(rawMessage, List.of("user01@example.com"));

            assertTrue(firstFailures.isEmpty());
            assertTrue(secondFailures.isEmpty());
            assertEquals(1, sessionRequests.get());
            assertEquals(1, principalQueries.get());
            assertEquals(1, mailboxQueries.get());
            assertEquals(2, uploads.get());
            assertEquals(2, imports.get());
        }
    }

    @Test
    void deliverUsesConfiguredApiKeyAsBearerCredential() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    if (!"Bearer API_test-key".equals(request.getHeader("Authorization"))) {
                        return new MockResponse().setResponseCode(401);
                    }

                    String path = request.getPath();
                    if ("GET".equals(request.getMethod()) && "/jmap/session".equals(path)) {
                        return json("""
                                {
                                  "apiUrl": "/jmap/api",
                                  "uploadUrl": "/jmap/upload/{accountId}"
                                }
                                """);
                    }
                    if ("POST".equals(request.getMethod()) && "/jmap/api".equals(path)) {
                        String body = request.getBody().readUtf8();
                        if (body.contains("\"Principal/query\"")) {
                            return json("""
                                    {
                                      "methodResponses": [
                                        ["Principal/query", {"ids": ["acc-1"]}, "principal-query"]
                                      ]
                                    }
                                    """);
                        }
                        if (body.contains("\"Mailbox/query\"")) {
                            return json("""
                                    {
                                      "methodResponses": [
                                        ["Mailbox/query", {"ids": ["0"]}, "mailbox-query"]
                                      ]
                                    }
                                    """);
                        }
                        if (body.contains("\"Email/import\"")) {
                            return json("""
                                    {
                                      "methodResponses": [
                                        ["Email/import", {"created": {"import-1": {"id": "msg-1"}}}, "email-import"]
                                      ]
                                    }
                                    """);
                        }
                    }
                    if ("POST".equals(request.getMethod()) && "/jmap/upload/acc-1".equals(path)) {
                        return json("{\"blobId\":\"blob-1\"}");
                    }
                    return new MockResponse().setResponseCode(500);
                }
            });
            server.start();

            Map<String, Object> values = new HashMap<>();
            values.put("enabled", true);
            values.put("baseUrl", server.url("/").toString());
            values.put("apiKey", " API_test-key ");
            values.put("lookupCacheTtlSeconds", 60);
            values.put("lookupCacheMaxEntries", 32);
            values.put("maxConcurrentRequests", 4);
            values.put("inboxMailboxId", "");
            StalwartApiClient client = new StalwartApiClient(new StalwartConfig(values), false);

            Map<String, String> failures = client.deliverToRecipients(
                    "From: sender@example.com\r\nTo: user01@example.com\r\n\r\nBody\r\n"
                            .getBytes(StandardCharsets.UTF_8),
                    List.of("user01@example.com"));

            assertTrue(failures.isEmpty());
            assertEquals(5, server.getRequestCount());
        }
    }

    private static StalwartConfig config(String baseUrl, String password, String inboxMailboxId) {
        Map<String, Object> map = new HashMap<>();
        map.put("enabled", true);
        map.put("baseUrl", baseUrl);
        map.put("username", "admin");
        map.put("password", password);
        map.put("connectTimeoutSeconds", 1);
        map.put("readTimeoutSeconds", 1);
        map.put("writeTimeoutSeconds", 1);
        map.put("lookupCacheTtlSeconds", 60);
        map.put("lookupCacheMaxEntries", 32);
        map.put("maxConcurrentRequests", 4);
        map.put("inboxMailboxId", inboxMailboxId);
        return new StalwartConfig(map);
    }

    private static MockResponse json(String body) {
        return new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody(body);
    }
}
