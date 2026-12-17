package com.mimecast.robin.storage.stalwart;

import com.mimecast.robin.config.StalwartConfig;
import com.mimecast.robin.http.SpreadDns;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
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

class StalwartApiClientTest {

    @AfterEach
    void tearDown() {
        StalwartApiClient.resetSharedForTest();
    }

    @Test
    void connectionsSpreadAcrossTheAddressesOfTheHost() {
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
    void sharedClientRefreshesWhenConfigChanges() {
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
