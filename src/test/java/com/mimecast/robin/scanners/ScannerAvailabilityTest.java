package com.mimecast.robin.scanners;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.mimecast.robin.config.server.ScannerConfig.Stage;
import com.mimecast.robin.smtp.InMemoryMessageSource;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class ScannerAvailabilityTest {
    private static final JsonObject ANSWER = new JsonObject();
    private final AtomicLong now = new AtomicLong(Long.MAX_VALUE - TimeUnit.SECONDS.toNanos(45));
    private final Stage stage = stage("first", 30);
    private ExternalScannerClient.Transport scanner = (ignoredStage, ignoredRequest) -> ANSWER;
    private final AtomicInteger asked = new AtomicInteger();
    private final ScannerAvailability availability = new ScannerAvailability((asking, request) -> {
        asked.incrementAndGet();
        return scanner.scan(asking, request);
    }, now::get);

    @Test
    void failsAtOnceWhileAStageDoesNotAnswer() throws IOException {
        timeOut();
        assertEquals(1, asked.get());
        assertThrows(ScannerAvailability.Unavailable.class, this::scan);
        after(29);
        assertThrows(ScannerAvailability.Unavailable.class, this::scan);
        assertEquals(1, asked.get());
        assertSame(ANSWER, availability.scan(stage("second", 30), null));

        // One scan tries the stage while the others go on failing at once.
        after(1);
        scanner = (ignoredStage, ignoredRequest) -> {
            assertThrows(ScannerAvailability.Unavailable.class, this::scan);
            throw new InterruptedIOException("timeout");
        };
        assertThrows(InterruptedIOException.class, this::scan);
        assertEquals(3, asked.get());
        scanner = (ignoredStage, ignoredRequest) -> ANSWER;
        after(29);
        assertThrows(ScannerAvailability.Unavailable.class, this::scan);
        assertEquals(3, asked.get());

        after(1);
        assertSame(ANSWER, scan());
        assertSame(ANSWER, scan());
        assertEquals(5, asked.get());
    }

    @Test
    void scanThatTimesOutWhileOthersAreAnsweredLeavesTheStageAvailable() throws IOException {
        scanner = (ignoredStage, ignoredRequest) -> {
            scanner = (answeringStage, answeredRequest) -> ANSWER;
            scan();
            throw new InterruptedIOException("timeout");
        };
        assertThrows(InterruptedIOException.class, this::scan);
        assertSame(ANSWER, scan());
        assertEquals(3, asked.get());
    }

    @Test
    void anyHttpResponseEndsAnOutageAndAFailureWithoutWaitingDoesNot() throws IOException {
        scanner = (ignoredStage, ignoredRequest) -> {
            throw new ConnectException("Connection refused");
        };
        assertThrows(ConnectException.class, this::scan);
        assertThrows(ConnectException.class, this::scan);
        assertEquals(2, asked.get());

        timeOut();
        after(30);
        scanner = (ignoredStage, ignoredRequest) -> {
            throw new ConnectException("Connection refused");
        };
        assertThrows(ConnectException.class, this::scan);
        scanner = (ignoredStage, ignoredRequest) -> {
            assertThrows(ScannerAvailability.Unavailable.class, this::scan);
            throw new ExternalScannerClient.HttpStatusException(503);
        };
        assertThrows(ExternalScannerClient.HttpStatusException.class, this::scan);
        scanner = (ignoredStage, ignoredRequest) -> ANSWER;
        assertSame(ANSWER, scan());
        assertEquals(6, asked.get());
    }

    @Test
    void scansRunningTogetherAllWaitOnceAndThenOnlyOneTriesTheStage() throws Exception {
        int messages = 8;
        ExecutorService pool = Executors.newFixedThreadPool(messages);
        try {
            CountDownLatch waiting = new CountDownLatch(messages);
            CountDownLatch release = new CountDownLatch(1);
            scanner = (ignoredStage, ignoredRequest) -> {
                waiting.countDown();
                await(release);
                throw new InterruptedIOException("timeout");
            };
            List<Future<Object>> scans = together(pool, messages);
            assertTrue(waiting.await(10, TimeUnit.SECONDS));
            release.countDown();
            for (Future<Object> scan : scans) {
                assertInstanceOf(InterruptedIOException.class, scan.get(10, TimeUnit.SECONDS));
            }
            assertEquals(messages, asked.get());

            after(30);
            CountDownLatch answer = new CountDownLatch(1);
            scanner = (ignoredStage, ignoredRequest) -> {
                await(answer);
                return ANSWER;
            };
            scans = together(pool, messages);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (scans.stream().filter(Future::isDone).count() < messages - 1 && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertEquals(messages + 1, asked.get());
            answer.countDown();
            int unavailable = 0;
            for (Future<Object> scan : scans) {
                Object outcome = scan.get(10, TimeUnit.SECONDS);
                if (outcome != ANSWER) {
                    assertInstanceOf(ScannerAvailability.Unavailable.class, outcome);
                    unavailable++;
                }
            }
            assertEquals(messages - 1, unavailable);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void stageWithoutRetrySecondsIsAskedEveryTime() {
        Stage always = stage("first", 0);
        scanner = (ignoredStage, ignoredRequest) -> {
            throw new InterruptedIOException("timeout");
        };
        assertThrows(InterruptedIOException.class, () -> availability.scan(always, null));
        assertThrows(InterruptedIOException.class, () -> availability.scan(always, null));
        assertEquals(2, asked.get());
    }

    @Test
    void scannerThatAcceptsARequestAndSendsNothingIsNotAnswering(@TempDir Path dir) throws Exception {
        try (ScannerFixture fixture = new ScannerFixture(dir)) {
            fixture.server().enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
            Stage silent = new Stage("first", URI.create("https://localhost:" + fixture.server().getPort()),
                    "synthetic-token", 1, 1024, 1024, null, 30);
            ScanRequest request = new ScanRequest("opaque", new InMemoryMessageSource(new byte[]{0}),
                    new Gson().toJsonTree(Map.of("request_id", "synthetic", "mode", "inline")).getAsJsonObject());
            ScannerAvailability client = new ScannerAvailability(fixture.transport());
            assertThrows(InterruptedIOException.class, () -> client.scan(silent, request));
            assertThrows(ScannerAvailability.Unavailable.class, () -> client.scan(silent, request));
        }
    }

    private JsonObject scan() throws IOException {
        return availability.scan(stage, null);
    }

    /**
     * @return Each scan's answer, or the exception it failed with.
     */
    private List<Future<Object>> together(ExecutorService pool, int messages) {
        List<Future<Object>> scans = new ArrayList<>();
        for (int i = 0; i < messages; i++) {
            scans.add(pool.submit(() -> {
                try {
                    return scan();
                } catch (IOException e) {
                    return e;
                }
            }));
        }
        return scans;
    }

    private static void await(CountDownLatch latch) throws InterruptedIOException {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Test was not released");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted");
        }
    }

    private void timeOut() {
        scanner = (ignoredStage, ignoredRequest) -> {
            throw new InterruptedIOException("timeout");
        };
        assertThrows(InterruptedIOException.class, this::scan);
        scanner = (ignoredStage, ignoredRequest) -> ANSWER;
    }

    private void after(int seconds) {
        now.addAndGet(TimeUnit.SECONDS.toNanos(seconds));
    }

    private static Stage stage(String id, int retrySeconds) {
        return new Stage(id, URI.create("https://scanner.example.net"), "synthetic-token", 30, 1024, 1024, null,
                retrySeconds);
    }
}
