package com.mimecast.robin.signing;

import com.google.gson.Gson;
import com.mimecast.robin.config.server.RspamdConfig.RobinAdminKeySourceConfig;
import com.mimecast.robin.signing.DkimKeySource.SigningKey;
import com.mimecast.robin.signing.DkimSigningMetrics.Reason;
import com.mimecast.robin.signing.RobinAdminDkimKeySource.Settings;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Robin Admin's signing key API, against a local HTTP server.
 * <p>Run apart from other tests, which may set up logging again while one here reads what is logged.
 */
@Isolated
class RobinAdminDkimKeySourceTest {
    private static final String API_KEY = "0123456789abcdef0123456789abcdef";
    private static final String PEM = "-----BEGIN PRIVATE KEY-----\nMIIBVQIBADANBgkqhkiG9w0BAQEFAASCAT8w\n"
            + "-----END PRIVATE KEY-----\n";

    @TempDir
    Path directory;

    private MockWebServer server;
    private Path apiKeyFile;
    private final AtomicLong clock = new AtomicLong();

    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        apiKeyFile = Files.writeString(directory.resolve("robin_admin_dkim_api_key"), API_KEY + "\n");
    }

    @AfterEach
    void tearDown() throws Exception {
        server.close();
    }

    @Test
    void aKeyIsAskedForWithTheApiKeyAndSignedWithAsAnswered() throws Exception {
        server.enqueue(json(new Gson().toJson(Map.of("domain", "sign.example.com", "selector", "s2026", "pem", PEM))));

        List<SigningKey> keys = source(60).lookup("Example.COM");

        assertEquals(1, keys.size());
        assertEquals("sign.example.com", keys.getFirst().domain());
        assertEquals("s2026", keys.getFirst().selector());
        assertEquals(PEM, keys.getFirst().pem().read());
        assertFalse(keys.getFirst().source().contains("PRIVATE"), "The key is never its source");
        RecordedRequest request = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(request);
        assertEquals("GET", request.getMethod());
        assertEquals("/api/dkim/signing-key?domain=example.com", request.getPath());
        assertEquals("Bearer " + API_KEY, request.getHeader("Authorization"), "The key file is trimmed");
    }

    @Test
    void theDomainIsEncodedAndAnAnswerWithoutOneSignsForTheSenderDomain() throws Exception {
        server.enqueue(json("{\"domain\":\"example.com\",\"selector\":\"s1\",\"pem\":\"x\"}"));
        server.enqueue(json("{\"selector\":\"s1\",\"pem\":\"x\"}"));
        RobinAdminDkimKeySource source = new RobinAdminDkimKeySource(new Settings(server.url("/base/").toString(),
                apiKeyFile.toString(), 5000, 60, 0), clock::get);

        source.lookup("ex&ample.com");
        assertEquals("/base/api/dkim/signing-key?domain=ex%26ample.com", server.takeRequest().getPath());

        assertEquals("example.org", source.lookup("example.org").getFirst().domain());
    }

    @Test
    void aDomainWithoutAKeyIsNotSignedAndItsAnswerIsKeptForCacheSeconds() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(404));
        server.enqueue(new MockResponse().setResponseCode(404));
        RobinAdminDkimKeySource source = source(60);

        assertEquals(List.of(), source.lookup("example.com"));
        clock.addAndGet(TimeUnit.SECONDS.toNanos(59));
        assertEquals(List.of(), source.lookup("example.com"));
        assertEquals(1, server.getRequestCount(), "Not asked again within cacheSeconds");

        clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
        assertEquals(List.of(), source.lookup("example.com"));
        assertEquals(2, server.getRequestCount(), "Asked again once the answer expires");
    }

    @Test
    void aKeyIsKeptForCacheSecondsAndEveryMessageAsksWithNone() throws Exception {
        server.enqueue(json("{\"domain\":\"example.com\",\"selector\":\"s1\",\"pem\":\"x\"}"));
        server.enqueue(json("{\"domain\":\"example.com\",\"selector\":\"s2\",\"pem\":\"x\"}"));
        RobinAdminDkimKeySource cached = source(60);

        assertEquals("s1", cached.lookup("example.com").getFirst().selector());
        assertEquals("s1", cached.lookup("EXAMPLE.com").getFirst().selector(), "Domains are kept in lower case");
        assertEquals(1, server.getRequestCount());
        clock.addAndGet(TimeUnit.SECONDS.toNanos(60));
        assertEquals("s2", cached.lookup("example.com").getFirst().selector(), "A rotated key is used once asked");

        server.enqueue(new MockResponse().setResponseCode(404));
        server.enqueue(new MockResponse().setResponseCode(404));
        RobinAdminDkimKeySource uncached = source(0);
        uncached.lookup("example.com");
        uncached.lookup("example.com");
        assertEquals(4, server.getRequestCount());
    }

    @Test
    void aBadRequestIsAnsweredAsADomainWithoutAKey() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(400));

        assertEquals(List.of(), source(60).lookup("example.com"));
    }

    @Test
    void theDomainsWarnedOfAsBadRequestsAreBounded() throws Exception {
        // A sender domain is whatever MAIL FROM gives, and each one warned of is remembered.
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                return new MockResponse().setResponseCode(400);
            }
        });
        RobinAdminDkimKeySource source = source(60);
        List<String> warnings = new CopyOnWriteArrayList<>();
        Logger logger = (Logger) LogManager.getLogger(RobinAdminDkimKeySource.class);
        Level previousLevel = logger.getLevel();
        AbstractAppender appender = new AbstractAppender("robin-admin-dkim-test", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                warnings.add(event.getMessage().getFormattedMessage());
            }
        };
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.WARN);
        try {
            for (int i = 0; i < RobinAdminDkimKeySource.MAX_WARNED_DOMAINS + 5; i++) {
                assertEquals(List.of(), source.lookup("bad" + i + ".example"));
            }
        } finally {
            logger.removeAppender(appender);
            logger.setLevel(previousLevel);
            appender.stop();
        }

        assertEquals(RobinAdminDkimKeySource.MAX_WARNED_DOMAINS, warnings.size());
    }

    @Test
    void aRefusedApiKeyIsUnauthorized() throws Exception {
        for (int status : new int[]{401, 403}) {
            server.enqueue(new MockResponse().setResponseCode(status));

            DkimLookupException refused = assertThrows(DkimLookupException.class,
                    () -> source(60).lookup("example.com"));

            assertEquals(Reason.KEY_UNAUTHORIZED, refused.getReason(), String.valueOf(status));
            assertFalse(refused.getMessage().contains(API_KEY));
        }
    }

    @Test
    void anApiKeyFileThatCannotBeReadIsUnauthorizedAndAskedForAgain() throws Exception {
        Files.delete(apiKeyFile);
        RobinAdminDkimKeySource source = source(60);

        DkimLookupException missing = assertThrows(DkimLookupException.class, () -> source.lookup("example.com"));
        assertEquals(Reason.KEY_UNAUTHORIZED, missing.getReason());
        assertEquals(0, server.getRequestCount());
        assertFalse(missing.getMessage().contains(API_KEY));

        // Emptied, as a key file being replaced can be: not sent as an empty bearer token.
        Files.writeString(apiKeyFile, " \n");
        DkimLookupException empty = assertThrows(DkimLookupException.class, () -> source.lookup("example.com"));
        assertEquals(Reason.KEY_UNAUTHORIZED, empty.getReason());
        assertTrue(empty.getMessage().contains("apiKeyFile is empty"), empty.getMessage());
        assertEquals(0, server.getRequestCount());

        Files.writeString(apiKeyFile, API_KEY);
        server.enqueue(new MockResponse().setResponseCode(404));
        assertEquals(List.of(), source.lookup("example.com"), "Not kept: a restored file is read at once");
    }

    @Test
    void serverErrorsFailTheLookupAndAreNotKept() throws Exception {
        for (int status : new int[]{500, 502, 503, 429, 301}) {
            server.enqueue(new MockResponse().setResponseCode(status).setHeader("Location", "http://elsewhere/"));
        }
        RobinAdminDkimKeySource source = source(60);

        for (int i = 0; i < 5; i++) {
            DkimLookupException failed = assertThrows(DkimLookupException.class, () -> source.lookup("example.com"));
            assertEquals(Reason.LOOKUP_FAILED, failed.getReason());
        }
        assertEquals(5, server.getRequestCount(), "Each failure asks again");
    }

    @Test
    void aConnectionRobinAdminClosedWhileItWasKeptIsReplacedWithoutFailingTheLookup() throws Exception {
        // As a Robin Admin that closes a kept connection after a few idle seconds, without saying so in its answer.
        server.enqueue(json("{\"domain\":\"example.com\",\"selector\":\"s1\",\"pem\":\"x\"}")
                .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END));
        server.enqueue(json("{\"domain\":\"example.org\",\"selector\":\"s1\",\"pem\":\"x\"}"));
        RobinAdminDkimKeySource source = source(60);
        assertEquals("example.com", source.lookup("example.com").getFirst().domain());

        assertEquals("example.org", source.lookup("example.org").getFirst().domain());
    }

    @Test
    void aRobinAdminThatDoesNotAnswerFailsTheLookupWithinTheTimeout() throws Exception {
        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
        RobinAdminDkimKeySource source = new RobinAdminDkimKeySource(new Settings(server.url("/").toString(),
                apiKeyFile.toString(), 250, 60, 0), clock::get);

        long started = System.nanoTime();
        DkimLookupException timedOut = assertThrows(DkimLookupException.class, () -> source.lookup("example.com"));

        assertEquals(Reason.LOOKUP_FAILED, timedOut.getReason());
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(3), "Bounded by timeoutMillis");
    }

    @Test
    void aRobinAdminThatIsDownFailsTheLookup() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        RobinAdminDkimKeySource source = new RobinAdminDkimKeySource(new Settings("http://127.0.0.1:" + closedPort,
                apiKeyFile.toString(), 1000, 60, 0), clock::get);

        assertEquals(Reason.LOOKUP_FAILED,
                assertThrows(DkimLookupException.class, () -> source.lookup("example.com")).getReason());
    }

    @Test
    void aMalformedAnswerFailsTheLookupWithoutLoggingIt() throws Exception {
        for (String body : List.of("not json", "[]", "{\"selector\":\"s1\"}", "{\"selector\":1,\"pem\":\"x\"}",
                "{\"selector\":\"s 1\",\"pem\":\"x\"}", "{\"domain\":\"a;b\",\"selector\":\"s1\",\"pem\":\"x\"}",
                "{\"selector\":\"s1\",\"pem\":\" \"}",
                "{\"selector\":\"s1\",\"pem\":\"" + "A".repeat(70_000) + "\"}",
                "{\"selector\":\"s1\",\"pem\":\"" + PEM.replace("\n", "\\n") + "\"")) {
            server.enqueue(json(body));

            DkimLookupException malformed = assertThrows(DkimLookupException.class,
                    () -> source(60).lookup("example.com"), body);

            assertEquals(Reason.LOOKUP_FAILED, malformed.getReason(), body);
            assertFalse(malformed.getMessage().contains("PRIVATE"), malformed.getMessage());
        }
    }

    @Test
    void theLastKeyIsUsedWhileRobinAdminFailsUntilItAnswersAgain() throws Exception {
        server.enqueue(json("{\"domain\":\"example.com\",\"selector\":\"s1\",\"pem\":\"x\"}"));
        server.enqueue(new MockResponse().setResponseCode(503));
        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
        server.enqueue(json("{\"domain\":\"example.com\",\"selector\":\"s2\",\"pem\":\"x\"}"));
        server.enqueue(new MockResponse().setResponseCode(500));
        RobinAdminDkimKeySource source = source(60, 3600);

        assertEquals("s1", source.lookup("example.com").getFirst().selector());
        clock.addAndGet(TimeUnit.SECONDS.toNanos(60));
        assertEquals("s1", source.lookup("example.com").getFirst().selector(), "Used while Robin Admin fails");
        assertEquals(2, server.getRequestCount());
        assertEquals("s1", source.lookup("example.com").getFirst().selector());
        assertEquals(2, server.getRequestCount(), "Not asked again within cacheSeconds, nor waited for");

        clock.addAndGet(TimeUnit.SECONDS.toNanos(60));
        assertEquals("s1", source.lookup("example.com").getFirst().selector(), "Used while Robin Admin times out");
        clock.addAndGet(TimeUnit.SECONDS.toNanos(60));
        assertEquals("s2", source.lookup("example.com").getFirst().selector(), "Robin Admin's new answer replaces it");
        clock.addAndGet(TimeUnit.SECONDS.toNanos(60));
        assertEquals("s2", source.lookup("example.com").getFirst().selector());
        assertEquals(5, server.getRequestCount());
    }

    @Test
    void aLookupThatFailsDoesNotPutBackTheKeyAnotherLookupReplacedMeanwhile() throws Exception {
        var asked = new java.util.concurrent.atomic.AtomicInteger();
        var failing = new java.util.concurrent.CountDownLatch(1);
        var fail = new java.util.concurrent.CountDownLatch(1);
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                int request_ = asked.incrementAndGet();
                if (request_ == 2) {
                    failing.countDown();
                    fail.await(5, TimeUnit.SECONDS);
                    return new MockResponse().setResponseCode(500);
                }
                return json("{\"domain\":\"example.com\",\"selector\":\"s" + request_ + "\",\"pem\":\"x\"}");
            }
        });
        RobinAdminDkimKeySource source = source(60, 3600);
        assertEquals("s1", source.lookup("example.com").getFirst().selector());
        clock.addAndGet(TimeUnit.SECONDS.toNanos(60));

        try (var executor = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var slow = executor.submit(() -> source.lookup("example.com").getFirst().selector());
            assertTrue(failing.await(5, TimeUnit.SECONDS));
            // The key was rotated, and another message gets the new one while that lookup waits.
            assertEquals("s3", source.lookup("example.com").getFirst().selector());
            fail.countDown();
            slow.get(5, TimeUnit.SECONDS);
        }

        assertEquals("s3", source.lookup("example.com").getFirst().selector(), "The retired key is not signed with again");
    }

    @Test
    void theLastAnswerWithoutAKeyOrRefusingTheApiKeyIsUsedWhileRobinAdminFails() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(404));
        server.enqueue(new MockResponse().setResponseCode(401));
        server.enqueue(new MockResponse().setResponseCode(502));
        server.enqueue(new MockResponse().setResponseCode(502));
        RobinAdminDkimKeySource source = source(60, 3600);

        assertEquals(List.of(), source.lookup("example.com"));
        assertThrows(DkimLookupException.class, () -> source.lookup("example.org"));
        clock.addAndGet(TimeUnit.SECONDS.toNanos(60));

        assertEquals(List.of(), source.lookup("example.com"), "Still not signed while Robin Admin fails");
        assertEquals(Reason.KEY_UNAUTHORIZED,
                assertThrows(DkimLookupException.class, () -> source.lookup("example.org")).getReason());
        assertEquals(4, server.getRequestCount());
    }

    @Test
    void anAnswerOlderThanStaleSecondsOrNoneFailsTheLookup() throws Exception {
        server.enqueue(json("{\"domain\":\"example.com\",\"selector\":\"s1\",\"pem\":\"x\"}"));
        server.enqueue(new MockResponse().setResponseCode(503));
        server.enqueue(new MockResponse().setResponseCode(503));
        server.enqueue(new MockResponse().setResponseCode(503));
        RobinAdminDkimKeySource source = source(60, 120);

        source.lookup("example.com");
        clock.addAndGet(TimeUnit.SECONDS.toNanos(119));
        assertEquals("s1", source.lookup("example.com").getFirst().selector());
        clock.addAndGet(TimeUnit.SECONDS.toNanos(60));
        assertEquals(Reason.LOOKUP_FAILED,
                assertThrows(DkimLookupException.class, () -> source.lookup("example.com")).getReason(),
                "Too old: deferred");
        assertEquals(Reason.LOOKUP_FAILED,
                assertThrows(DkimLookupException.class, () -> source.lookup("example.org")).getReason(),
                "No answer at all, as after a restart: deferred");
    }

    @Test
    void staleSecondsZeroFailsTheLookupWheneverRobinAdminFails() throws Exception {
        server.enqueue(json("{\"domain\":\"example.com\",\"selector\":\"s1\",\"pem\":\"x\"}"));
        server.enqueue(new MockResponse().setResponseCode(503));
        RobinAdminDkimKeySource source = source(60, 0);

        source.lookup("example.com");
        clock.addAndGet(TimeUnit.SECONDS.toNanos(60));
        assertEquals(Reason.LOOKUP_FAILED,
                assertThrows(DkimLookupException.class, () -> source.lookup("example.com")).getReason());
    }

    @Test
    void withCacheSecondsZeroEveryMessageAsksButTheLastKeyIsUsedWhileRobinAdminFails() throws Exception {
        server.enqueue(json("{\"domain\":\"example.com\",\"selector\":\"s1\",\"pem\":\"x\"}"));
        server.enqueue(new MockResponse().setResponseCode(503));
        server.enqueue(new MockResponse().setResponseCode(503));
        RobinAdminDkimKeySource source = source(0, 3600);

        source.lookup("example.com");
        assertEquals("s1", source.lookup("example.com").getFirst().selector());
        assertEquals("s1", source.lookup("example.com").getFirst().selector());
        assertEquals(3, server.getRequestCount());
    }

    @Test
    void theSharedKeySourceIsKeptUntilItsSettingsChange() {
        RobinAdminKeySourceConfig config = new RobinAdminKeySourceConfig(Map.of(
                "url", server.url("/").toString(), "apiKeyFile", apiKeyFile.toString()));
        try {
            RobinAdminDkimKeySource first = RobinAdminDkimKeySource.getInstance(config);
            assertSame(first, RobinAdminDkimKeySource.getInstance(config));

            RobinAdminDkimKeySource changed = RobinAdminDkimKeySource.getInstance(new RobinAdminKeySourceConfig(Map.of(
                    "url", server.url("/").toString(), "apiKeyFile", apiKeyFile.toString(), "cacheSeconds", 5)));
            assertNotSame(first, changed);
        } finally {
            RobinAdminDkimKeySource.reset();
        }
    }

    private RobinAdminDkimKeySource source(int cacheSeconds) {
        return source(cacheSeconds, 0);
    }

    private RobinAdminDkimKeySource source(int cacheSeconds, int staleSeconds) {
        return new RobinAdminDkimKeySource(new Settings(server.url("/").toString(), apiKeyFile.toString(), 5000,
                cacheSeconds, staleSeconds), clock::get);
    }

    private static MockResponse json(String body) {
        return new MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(body);
    }
}
