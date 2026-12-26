package com.mimecast.robin.bots;

import com.mimecast.robin.config.server.BotConfig;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.connection.LogCapture;
import com.mimecast.robin.smtp.session.Session;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.apache.logging.log4j.LogManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

// Failures must not reach a BotRetrySpool installed by BotRetrySpoolTest.
@ResourceLock("bot-retry-spool")
class BotEndpointCallerTest {

    @Test
    void testPostJsonWithBasicAuthAndHeaders() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(200));
            server.start();

            Session session = new Session();
            session.putMagic("botSecret", "user:pass");
            session.putMagic("tenant", "acme");
            session.addEnvelope(new MessageEnvelope().setMail("sender@example.com").addRcpt("recipient@example.com"));
            Connection connection = new Connection(session);

            Map<String, Object> map = new HashMap<>();
            map.put("endpoint", server.url("/dmarc").toString());
            map.put("authType", "basic");
            map.put("authValue", "{$botSecret}");
            map.put("headers", Map.of("X-Tenant", "{$tenant}"));
            BotConfig.BotDefinition botDefinition = new BotConfig.BotDefinition(map);

            BotEndpointCaller.postJson("{\"ok\":true}", connection, botDefinition, "dmarc", LogManager.getLogger(getClass()));

            RecordedRequest request = server.takeRequest(2, TimeUnit.SECONDS);
            assertNotNull(request);
            assertEquals("POST", request.getMethod());
            assertEquals("application/json; charset=utf-8", request.getHeader("Content-Type"));
            String expectedAuth = "Basic " + Base64.getEncoder().encodeToString("user:pass".getBytes(StandardCharsets.UTF_8));
            assertEquals(expectedAuth, request.getHeader("Authorization"));
            assertEquals("acme", request.getHeader("X-Tenant"));
        }
    }

    @Test
    void testPostJsonWithBearerAuth() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(200));
            server.start();

            Session session = new Session();
            session.addEnvelope(new MessageEnvelope().setMail("sender@example.com").addRcpt("recipient@example.com"));
            Connection connection = new Connection(session);

            Map<String, Object> map = new HashMap<>();
            map.put("endpoint", server.url("/tlsrpt").toString());
            map.put("authType", "bearer");
            map.put("authValue", "token123");
            map.put("headers", Map.of());
            BotConfig.BotDefinition botDefinition = new BotConfig.BotDefinition(map);

            BotEndpointCaller.postJson("{\"ok\":true}", connection, botDefinition, "tlsrpt", LogManager.getLogger(getClass()));

            RecordedRequest request = server.takeRequest(2, TimeUnit.SECONDS);
            assertNotNull(request);
            assertEquals("Bearer token123", request.getHeader("Authorization"));
        }
    }

    @Test
    void aHeaderValueThatIsNotValidIsNotLogged() {
        String secret = UUID.randomUUID().toString();
        Session session = new Session();
        session.addEnvelope(new MessageEnvelope().setMail("sender@example.com").addRcpt("recipient@example.com"));
        BotConfig.BotDefinition botDefinition = new BotConfig.BotDefinition(new HashMap<>(Map.of(
                "endpoint", "http://localhost:1/" + secret.hashCode(), "headers", Map.of("X-Api-Key", secret + "\u0001"))));

        try (LogCapture capture = new LogCapture(BotEndpointCallerTest.class)) {
            BotEndpointCaller.postJson("{}", new Connection(session), botDefinition, "dmarc", LogManager.getLogger(BotEndpointCallerTest.class));

            assertTrue(capture.getLog().contains("X-Api-Key"), "The log names the header");
            assertFalse(capture.getLog().contains(secret), "The log has no value");
        }
    }

    @Test
    void testPostJsonWithNoAuth() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(200));
            server.start();

            Session session = new Session();
            session.addEnvelope(new MessageEnvelope().setMail("sender@example.com").addRcpt("recipient@example.com"));
            Connection connection = new Connection(session);

            Map<String, Object> map = new HashMap<>();
            map.put("endpoint", server.url("/forensic").toString());
            map.put("authType", "none");
            map.put("authValue", "");
            map.put("headers", Map.of("X-Test", "v"));
            BotConfig.BotDefinition botDefinition = new BotConfig.BotDefinition(map);

            BotEndpointCaller.postJson("{\"ok\":true}", connection, botDefinition, "forensic", LogManager.getLogger(getClass()));

            RecordedRequest request = server.takeRequest(2, TimeUnit.SECONDS);
            assertNotNull(request);
            assertNull(request.getHeader("Authorization"));
            assertEquals("v", request.getHeader("X-Test"));
        }
    }

    @Test
    void testPostJsonStopsCallingEndpointWhileCircuitIsOpen() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            for (int i = 0; i < 5; i++) {
                server.enqueue(new MockResponse().setResponseCode(503));
            }
            server.start();

            Session session = new Session();
            session.addEnvelope(new MessageEnvelope().setMail("sender@example.com").addRcpt("recipient@example.com"));
            Connection connection = new Connection(session);

            Map<String, Object> map = new HashMap<>();
            map.put("endpoint", server.url("/unavailable").toString());
            BotConfig.BotDefinition botDefinition = new BotConfig.BotDefinition(map);

            for (int i = 0; i < 6; i++) {
                BotEndpointCaller.postJson("{\"ok\":true}", connection, botDefinition, "dmarc",
                        LogManager.getLogger(getClass()));
            }

            assertEquals(5, server.getRequestCount());
        }
    }
}
