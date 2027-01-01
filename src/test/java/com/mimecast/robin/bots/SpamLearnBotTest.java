package com.mimecast.robin.bots;

import com.mimecast.robin.config.server.BotConfig;
import com.mimecast.robin.main.Factories;
import com.mimecast.robin.mime.EmailParser;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.session.Session;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class SpamLearnBotTest {
    private static final String FIRST = "From: seller@spam.test\r\nSubject: Offer one\r\n\r\nBuy now.\r\n";
    private static final String SECOND = "From: seller@spam.test\r\nSubject: Offer two\r\n\r\nBuy more.\r\n";

    private static String report(String... enclosed) {
        StringBuilder raw = new StringBuilder("From: user@example.com\r\nSubject: Fwd: junk\r\n"
                + "Content-Type: multipart/mixed; boundary=b\r\n\r\n"
                + "--b\r\nContent-Type: text/plain\r\n\r\nThis is junk.\r\n");
        for (String message : enclosed) {
            raw.append("--b\r\nContent-Type: message/rfc822\r\nContent-Disposition: attachment\r\n\r\n").append(message);
        }
        return raw.append("--b--\r\n").toString();
    }

    private static Connection connection(String raw) {
        Session session = new Session();
        session.setUsername("user@example.com");
        session.setAuth(true);
        session.putMagic("controllerPassword", "s3cret");
        session.addEnvelope(new MessageEnvelope().setMail("user@example.com").addRcpt("spam@example.com")
                .setBytes(raw.getBytes(StandardCharsets.US_ASCII)));
        return new Connection(session);
    }

    private static BotConfig.BotDefinition definition(MockWebServer server, String botName, Map<String, Object> extra) {
        Map<String, Object> map = new HashMap<>();
        map.put("botName", botName);
        map.put("endpoint", server.url("/").toString());
        map.putAll(extra);
        return new BotConfig.BotDefinition(map);
    }

    private static void process(SpamLearnBot bot, String raw, BotConfig.BotDefinition definition) throws Exception {
        try (EmailParser parser = new EmailParser(new ByteArrayInputStream(raw.getBytes(StandardCharsets.US_ASCII))).parse()) {
            bot.process(connection(raw), parser, "spam@example.com", definition);
        }
    }

    @Test
    void bothBotsAreRegistered() {
        assertEquals("learnspam", Factories.getBot("learnspam").orElseThrow().getName());
        assertEquals("learnham", Factories.getBot("LearnHam").orElseThrow().getName());
    }

    @Test
    void everyAttachedMessageIsLearnedAsSpamWithTheControllerPassword() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(200).setBody("{\"success\":true}"));
            server.enqueue(new MockResponse().setResponseCode(200).setBody("{\"success\":true}"));
            server.start();

            process(new SpamLearnBot(true), report(FIRST, SECOND), definition(server, "learnspam",
                    Map.of("authValue", "{$controllerPassword}", "headers", Map.of("X-Source", "robin"))));

            assertEquals(2, server.getRequestCount());
            RecordedRequest first = server.takeRequest(2, TimeUnit.SECONDS);
            assertNotNull(first);
            assertEquals("POST", first.getMethod());
            assertEquals("/learnspam", first.getPath());
            assertEquals("s3cret", first.getHeader("Password"));
            assertEquals("robin", first.getHeader("X-Source"));
            assertEquals("spam@example.com", first.getHeader("X-Robin-Report-Address"));
            assertEquals("user@example.com", first.getHeader("X-Robin-Reporter"));
            assertNotNull(first.getHeader("X-Robin-Session"));
            assertNull(first.getHeader("Authorization"));
            assertEquals(FIRST, first.getBody().readUtf8());
            RecordedRequest second = server.takeRequest(2, TimeUnit.SECONDS);
            assertNotNull(second);
            assertEquals(SECOND, second.getBody().readUtf8());
        }
    }

    @Test
    void aServiceThatKeepsReportsIsSignedInToLikeTheOtherReportEndpoints() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(200));
            server.enqueue(new MockResponse().setResponseCode(200));
            server.start();
            Connection connection = connection(FIRST);
            byte[] message = FIRST.getBytes(StandardCharsets.US_ASCII);

            BotConfig.BotDefinition bearer = definition(server, "learnspam", Map.of("authType", "bearer", "authValue", "{$controllerPassword}"));
            new SpamLearnBot(true).learn(bearer.getEndpoint(), message, "spam@example.com", connection, bearer);
            RecordedRequest first = server.takeRequest(2, TimeUnit.SECONDS);
            assertNotNull(first);
            assertEquals("Bearer s3cret", first.getHeader("Authorization"));
            assertNull(first.getHeader("Password"));

            BotConfig.BotDefinition basic = definition(server, "learnham", Map.of("authType", "basic", "authValue", "robin:s3cret"));
            new SpamLearnBot(false).learn(basic.getEndpoint(), message, "ham@example.com", connection, basic);
            RecordedRequest second = server.takeRequest(2, TimeUnit.SECONDS);
            assertNotNull(second);
            assertEquals("/learnham", second.getPath());
            assertEquals("Basic cm9iaW46czNjcmV0", second.getHeader("Authorization"));
            assertEquals("ham@example.com", second.getHeader("X-Robin-Report-Address"));
        }
    }

    @Test
    void aReporterThatCannotBeSentAsAHeaderIsLeftOutAndTheReportStillLearned() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(200));
            server.enqueue(new MockResponse().setResponseCode(200));
            server.start();
            BotConfig.BotDefinition definition = definition(server, "learnspam", Map.of());
            byte[] message = FIRST.getBytes(StandardCharsets.US_ASCII);

            Connection international = connection(FIRST);
            international.getSession().setUsername("j\u00fcrgen@example.com");
            assertEquals(SpamLearnBot.Outcome.LEARNED,
                    new SpamLearnBot(true).learn(definition.getEndpoint(), message, "spam@example.com", international, definition));
            RecordedRequest first = server.takeRequest(2, TimeUnit.SECONDS);
            assertNotNull(first);
            assertNull(first.getHeader("X-Robin-Reporter"));
            assertEquals("spam@example.com", first.getHeader("X-Robin-Report-Address"));

            // A sign-in that failed leaves its name on the session.
            Connection unsigned = connection(FIRST);
            unsigned.getSession().setAuth(false);
            new SpamLearnBot(true).learn(definition.getEndpoint(), message, "spam@example.com", unsigned, definition);
            RecordedRequest second = server.takeRequest(2, TimeUnit.SECONDS);
            assertNotNull(second);
            assertNull(second.getHeader("X-Robin-Reporter"));
        }
    }

    @Test
    void aHeaderThatCannotBeSentFailsTheReportWithoutCallingTheEndpoint() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            BotConfig.BotDefinition definition = definition(server, "learnspam", Map.of("headers", Map.of("X-Secret", "line\nbreak")));

            assertEquals(SpamLearnBot.Outcome.FAILED, new SpamLearnBot(true).learn(definition.getEndpoint(),
                    FIRST.getBytes(StandardCharsets.US_ASCII), "spam@example.com", connection(FIRST), definition));
            assertEquals(0, server.getRequestCount());
        }
    }

    @Test
    void theHamBotLearnsAsHamAndSendsNoPasswordWhenNoneIsSet() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(200));
            server.start();

            process(new SpamLearnBot(false), report(FIRST), definition(server, "learnham", Map.of()));

            RecordedRequest request = server.takeRequest(2, TimeUnit.SECONDS);
            assertNotNull(request);
            assertEquals("/learnham", request.getPath());
            assertNull(request.getHeader("Password"));
        }
    }

    @Test
    void aReportWithNoAttachedMessageIsNotLearned() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();

            process(new SpamLearnBot(true), report(), definition(server, "learnspam", Map.of()));

            assertEquals(0, server.getRequestCount());
        }
    }

    @Test
    void aReportWithNoAttachedMessageIsLearnedWholeWhenAsked() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(200));
            server.start();
            String raw = report();

            process(new SpamLearnBot(true), raw, definition(server, "learnspam", Map.of("wholeMessage", true)));

            RecordedRequest request = server.takeRequest(2, TimeUnit.SECONDS);
            assertNotNull(request);
            assertEquals(raw, request.getBody().readUtf8());
        }
    }

    @Test
    void anAttachedMessageIsPreferredOverTheWholeReport() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(200));
            server.start();

            process(new SpamLearnBot(true), report(FIRST), definition(server, "learnspam", Map.of("wholeMessage", true)));

            assertEquals(1, server.getRequestCount());
            assertEquals(FIRST, server.takeRequest(2, TimeUnit.SECONDS).getBody().readUtf8());
        }
    }

    @Test
    void aMessageAttachedToAnAttachedMessageIsNotLearnedApart() throws Exception {
        String carrier = "From: seller@spam.test\r\nSubject: Offer with a copy\r\n"
                + "Content-Type: multipart/mixed; boundary=n\r\n\r\n"
                + "--n\r\nContent-Type: text/plain\r\n\r\nSee the attached.\r\n"
                + "--n\r\nContent-Type: message/rfc822\r\n\r\n" + FIRST
                + "--n--\r\n";
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(200));
            server.enqueue(new MockResponse().setResponseCode(200));
            server.start();

            // The limit counts the messages reported, not the one within the first.
            process(new SpamLearnBot(true), report(carrier, SECOND), definition(server, "learnspam", Map.of("maxMessages", 2L)));

            assertEquals(2, server.getRequestCount());
            assertEquals(carrier, server.takeRequest(2, TimeUnit.SECONDS).getBody().readUtf8());
            assertEquals(SECOND, server.takeRequest(2, TimeUnit.SECONDS).getBody().readUtf8());
        }
    }

    @Test
    void onlyTheFirstMessagesUpToTheLimitAreLearned() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(200));
            server.start();

            process(new SpamLearnBot(true), report(FIRST, SECOND), definition(server, "learnspam", Map.of("maxMessages", 1L)));

            assertEquals(1, server.getRequestCount());
            assertEquals(FIRST, server.takeRequest(2, TimeUnit.SECONDS).getBody().readUtf8());
        }
    }

    @Test
    void theOutcomeTellsLearnedFromAlreadyKnownFromRefused() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(200));
            server.enqueue(new MockResponse().setResponseCode(208));
            server.enqueue(new MockResponse().setResponseCode(403));
            server.start();
            SpamLearnBot bot = new SpamLearnBot(true);
            BotConfig.BotDefinition definition = definition(server, "learnspam", Map.of());
            Connection connection = connection(FIRST);
            byte[] message = FIRST.getBytes(StandardCharsets.US_ASCII);
            String endpoint = definition.getEndpoint();

            assertEquals(SpamLearnBot.Outcome.LEARNED, bot.learn(endpoint, message, "spam@example.com", connection, definition));
            assertEquals(SpamLearnBot.Outcome.ALREADY_KNOWN, bot.learn(endpoint, message, "spam@example.com", connection, definition));
            assertEquals(SpamLearnBot.Outcome.FAILED, bot.learn(endpoint, message, "spam@example.com", connection, definition));
        }
    }

    @Test
    void aControllerThatCannotBeReachedFailsWithoutThrowing() throws Exception {
        String endpoint;
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            endpoint = server.url("/").toString();
        }
        SpamLearnBot bot = new SpamLearnBot(true);
        BotConfig.BotDefinition definition = new BotConfig.BotDefinition(new HashMap<>(Map.of(
                "botName", "learnspam", "endpoint", endpoint)));

        assertEquals(SpamLearnBot.Outcome.FAILED,
                bot.learn(endpoint, FIRST.getBytes(StandardCharsets.US_ASCII), "spam@example.com", connection(FIRST), definition));
        assertDoesNotThrow(() -> process(bot, report(FIRST), definition));
    }

    @Test
    void aBotWithNoEndpointDoesNothing() throws Exception {
        BotConfig.BotDefinition definition = new BotConfig.BotDefinition(new HashMap<>(Map.of("botName", "learnspam")));

        assertDoesNotThrow(() -> process(new SpamLearnBot(true), report(FIRST), definition));
    }

    @Test
    void reportingBotsRequireAnAuthenticatedSenderUnlessToldOtherwise() {
        assertTrue(new BotConfig.BotDefinition(new HashMap<>(Map.of("botName", "learnspam"))).isRequireAuth());
        assertTrue(new BotConfig.BotDefinition(new HashMap<>(Map.of("botName", "LearnHam"))).isRequireAuth());
        assertFalse(new BotConfig.BotDefinition(new HashMap<>(Map.of("botName", "learnspam", "requireAuth", false))).isRequireAuth());
        assertFalse(new BotConfig.BotDefinition(new HashMap<>(Map.of("botName", "dmarc"))).isRequireAuth());
        assertTrue(new BotConfig.BotDefinition(new HashMap<>(Map.of("botName", "dmarc", "requireAuth", true))).isRequireAuth());
    }

    @Test
    void theMessageLimitDefaultsToTwentyAndIsAtLeastOne() {
        assertEquals(20, new BotConfig.BotDefinition(new HashMap<>(Map.of("botName", "learnspam"))).getMaxMessages());
        assertEquals(1, new BotConfig.BotDefinition(new HashMap<>(Map.of("botName", "learnspam", "maxMessages", 0L))).getMaxMessages());
    }
}
