package com.mimecast.robin.smtp.security;

import com.mimecast.robin.config.server.DistributedRateConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.parallel.Isolated;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A hung or unreachable distributed rate limiting Redis must cost callers no more than its timeout,
 * once, and nothing while it is known to be unavailable.
 * <p>Run alone, since it measures how long calls take.
 */
@Isolated
class DistributedRedisTest {
    private final AtomicLong clock = new AtomicLong();
    private HungServer hung;

    @BeforeEach
    void start() throws IOException {
        hung = new HungServer();
    }

    @AfterEach
    void stop() throws IOException {
        hung.close();
    }

    private DistributedRedis redis(int port) {
        return redis(port, 200);
    }

    private DistributedRedis redis(int port, int timeoutMillis) {
        return new DistributedRedis(new DistributedRateConfig(Map.of("enabled", true, "host", "127.0.0.1",
                "port", port, "timeoutMillis", timeoutMillis, "retrySeconds", 5, "poolMaxTotal", 2)), clock::get);
    }

    @Test
    void aHungRedisCostsOneTimeoutThenCallsFailAtOnceUntilTheRetry() {
        try (DistributedRedis redis = redis(hung.port())) {
            long started = System.nanoTime();
            assertThrows(DistributedRedis.Unavailable.class, () -> redis.call("get", jedis -> jedis.get("key")));
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 2000, "Bounded by the timeout");
            assertTrue(redis.isUnavailable());
            int connections = hung.accepted.get();

            started = System.nanoTime();
            for (int i = 0; i < 100; i++) {
                assertThrows(DistributedRedis.Unavailable.class, () -> redis.call("get", jedis -> jedis.get("key")));
            }
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 200, "Calls fail at once");
            assertEquals(connections, hung.accepted.get(), "Redis is not tried before the retry");

            clock.addAndGet(TimeUnit.SECONDS.toNanos(5));
            assertThrows(DistributedRedis.Unavailable.class, () -> redis.call("get", jedis -> jedis.get("key")));
            assertTrue(hung.accepted.get() > connections, "Redis is tried again after the retry");
        }
    }

    @Test
    void onlyOneCallTriesRedisAgainAtATime() throws Exception {
        // A long timeout, so the probe is surely still waiting when the other call returns.
        try (DistributedRedis redis = redis(hung.port(), 2000)) {
            assertThrows(DistributedRedis.Unavailable.class, () -> redis.call("get", jedis -> jedis.get("key")));
            clock.addAndGet(TimeUnit.SECONDS.toNanos(5));

            int connections = hung.accepted.get();
            try (var executor = Executors.newSingleThreadExecutor()) {
                var probe = executor.submit(() -> redis.call("probe", jedis -> jedis.get("key")));
                // The probe has connected, so it waits on the hung Redis for its timeout.
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (hung.accepted.get() == connections && System.nanoTime() < deadline) {
                    Thread.onSpinWait();
                }
                assertTrue(hung.accepted.get() > connections, "The probe tries Redis");
                assertThrows(DistributedRedis.Unavailable.class, () -> redis.call("get", jedis -> jedis.get("key")));
                assertFalse(probe.isDone(), "Other calls fail at once while one tries Redis");
                assertEquals(connections + 1, hung.accepted.get(), "Only the probe tries Redis");
                assertThrows(Exception.class, probe::get);
            }
        }
    }

    @Test
    void sentinelsThatDoNotAnswerAreAnOutageNotAStartupFailure() {
        try (DistributedRedis redis = sentinelRedis(hung.port())) {
            assertEquals(0, hung.accepted.get(), "Sentinels are asked on the first call, not at startup");

            long started = System.nanoTime();
            assertThrows(DistributedRedis.Unavailable.class, () -> redis.call("get", jedis -> jedis.get("key")));
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 2000, "Bounded by the timeout");
            assertTrue(redis.isUnavailable());
            int connections = hung.accepted.get();

            assertThrows(DistributedRedis.Unavailable.class, () -> redis.call("get", jedis -> jedis.get("key")));
            assertEquals(connections, hung.accepted.get(), "Sentinels are not asked again before the retry");

            clock.addAndGet(TimeUnit.SECONDS.toNanos(5));
            assertThrows(DistributedRedis.Unavailable.class, () -> redis.call("get", jedis -> jedis.get("key")));
            assertTrue(hung.accepted.get() > connections, "Sentinels are asked again after the retry");
        }
    }

    @Test
    void callsWaitingOnAFailedSentinelLookupDoNotEachRepeatIt() throws Exception {
        try (DistributedRedis redis = sentinelRedis(hung.port()); var executor = Executors.newFixedThreadPool(10)) {
            var calls = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 10; i++) {
                calls.add(executor.submit(() ->
                        assertThrows(DistributedRedis.Unavailable.class, () -> redis.call("get", jedis -> jedis.get("key")))));
            }
            for (var call : calls) {
                call.get(10, TimeUnit.SECONDS);
            }
            assertEquals(1, hung.accepted.get(), "One lookup, failed once for every waiting call");
        }
    }

    @Test
    void callsFailAtOnceWhileTheSentinelsAreAskedForTheMaster() throws Exception {
        // A long timeout, so the call asking the sentinels is surely still waiting on them.
        try (DistributedRedis redis = slowSentinelRedis(hung.port()); var executor = Executors.newSingleThreadExecutor()) {
            var first = executor.submit(() -> redis.call("first", jedis -> jedis.get("key")));
            awaitConnections(1);
            assertFailsAtOnce(redis);
            assertFalse(first.isDone(), "Other calls fail at once while one asks the sentinels");
            assertThrows(Exception.class, first::get);
            assertTrue(redis.isUnavailable());

            clock.addAndGet(TimeUnit.SECONDS.toNanos(5));
            var probe = executor.submit(() -> redis.call("probe", jedis -> jedis.get("key")));
            awaitConnections(2);
            assertFailsAtOnce(redis);
            assertTrue(redis.isUnavailable());
            assertFalse(probe.isDone(), "Other calls fail at once while the probe asks the sentinels");
            assertEquals(2, hung.accepted.get(), "Only the probe asks the sentinels");
            assertThrows(Exception.class, probe::get);
        }
    }

    @Test
    void closingWhileTheSentinelsAreAskedClosesThePoolTheyAnswerFor() throws Exception {
        try (SlowSentinel sentinel = new SlowSentinel(); var executor = Executors.newFixedThreadPool(2)) {
            DistributedRedis redis = slowSentinelRedis(sentinel.port());
            var call = executor.submit(() -> redis.call("get", jedis -> jedis.get("key")));
            assertTrue(sentinel.asked.await(5, TimeUnit.SECONDS));
            executor.submit(redis::close).get(1, TimeUnit.SECONDS);

            sentinel.release.countDown();
            var error = assertThrows(ExecutionException.class, () -> call.get(5, TimeUnit.SECONDS));
            assertInstanceOf(DistributedRedis.Unavailable.class, error.getCause());
            // A pool left open would keep listening to the sentinel for fail-overs.
            Thread.sleep(500);
            assertEquals(sentinel.subscribed.get(), sentinel.unsubscribed.get(), "The pool made is closed");
        }
    }

    private DistributedRedis slowSentinelRedis(int sentinelPort) {
        return new DistributedRedis(new DistributedRateConfig(Map.of("enabled", true, "timeoutMillis", 2000,
                "retrySeconds", 5, "poolMaxTotal", 2,
                "sentinel", Map.of("master", "robin-limits", "nodes", List.of("127.0.0.1:" + sentinelPort)))), clock::get);
    }

    private void awaitConnections(int connections) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (hung.accepted.get() < connections && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertEquals(connections, hung.accepted.get());
    }

    private static void assertFailsAtOnce(DistributedRedis redis) {
        long started = System.nanoTime();
        assertThrows(DistributedRedis.Unavailable.class, () -> redis.call("get", jedis -> jedis.get("key")));
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 500, "Fails at once");
    }

    @Test
    void aSentinelMasterNeedsSentinels() {
        assertThrows(IllegalArgumentException.class, () -> new DistributedRedis(new DistributedRateConfig(Map.of(
                "enabled", true, "sentinel", Map.of("master", "robin-limits")))));
    }

    @Test
    void connectionsCarryTheAclUserAndCheckTheServerNameOverTls() {
        var client = DistributedRedis.clientConfig(300, "robin", "secret", true);
        assertEquals("robin", client.getUser());
        assertEquals("secret", client.getPassword());
        assertTrue(client.isSsl());
        assertEquals("HTTPS", client.getSslParameters().getEndpointIdentificationAlgorithm());
        assertEquals(300, client.getSocketTimeoutMillis());

        var plain = DistributedRedis.clientConfig(300, "", "", false);
        assertNull(plain.getUser());
        assertNull(plain.getPassword());
        assertFalse(plain.isSsl());
    }

    private DistributedRedis sentinelRedis(int sentinelPort) {
        return new DistributedRedis(new DistributedRateConfig(Map.of("enabled", true, "timeoutMillis", 200,
                "retrySeconds", 5, "poolMaxTotal", 2,
                "sentinel", Map.of("master", "robin-limits", "nodes", List.of("127.0.0.1:" + sentinelPort)))), clock::get);
    }

    @Test
    void manyCallersOfAHungRedisAreNotHeldWaitingForPooledConnections() throws Exception {
        try (DistributedRedis redis = redis(hung.port()); var executor = Executors.newFixedThreadPool(20)) {
            List<Long> times = new CopyOnWriteArrayList<>();
            var calls = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 20; i++) {
                calls.add(executor.submit(() -> {
                    long started = System.nanoTime();
                    assertThrows(DistributedRedis.Unavailable.class, () -> redis.call("get", jedis -> jedis.get("key")));
                    times.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
                }));
            }
            for (var call : calls) {
                call.get(10, TimeUnit.SECONDS);
            }
            assertTrue(times.stream().allMatch(time -> time < 2000), times.toString());
        }
    }

    @Test
    void aCallRedisRefusesFailsAloneWithoutAnOutage() throws IOException {
        try (RefusingServer refusing = new RefusingServer(); DistributedRedis redis = redis(refusing.port())) {
            var error = assertThrows(DistributedRedis.Unavailable.class,
                    () -> redis.call("eval", jedis -> jedis.get("key")));
            assertTrue(error.getMessage().contains("WRONGTYPE"), error.getMessage());
            assertFalse(redis.isUnavailable(), "Redis answers, so it is not unavailable");

            int commands = refusing.commands.get();
            assertThrows(DistributedRedis.Unavailable.class, () -> redis.call("eval", jedis -> jedis.get("key")));
            assertTrue(refusing.commands.get() > commands, "The next call still uses Redis");
        }
    }

    @Test
    void aRefusedProbeEndsTheOutage() throws IOException {
        try (RefusingServer refusing = new RefusingServer(); DistributedRedis redis = redis(refusing.port())) {
            refusing.hang.set(true);
            assertThrows(DistributedRedis.Unavailable.class, () -> redis.call("get", jedis -> jedis.get("key")));
            assertTrue(redis.isUnavailable());

            refusing.hang.set(false);
            clock.addAndGet(TimeUnit.SECONDS.toNanos(5));
            assertThrows(DistributedRedis.Unavailable.class, () -> redis.call("get", jedis -> jedis.get("key")));
            assertFalse(redis.isUnavailable(), "Redis answered the probe");
        }
    }

    @Test
    void anUnreachableRedisFailsAtOnceAfterTheFirstCall() {
        try (DistributedRedis redis = redis(1)) {
            assertThrows(DistributedRedis.Unavailable.class, () -> redis.call("get", jedis -> jedis.get("key")));
            assertTrue(redis.isUnavailable());
            long started = System.nanoTime();
            assertThrows(DistributedRedis.Unavailable.class, () -> redis.call("get", jedis -> jedis.get("key")));
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 50);
        }
    }

    /**
     * Recovery through a proxy to a real Redis that stops answering and starts again.
     * <p>Requires a Redis instance on localhost:6379; runs only if REDIS_TEST_ENABLED is set.
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "REDIS_TEST_ENABLED", matches = "true")
    void callsUseRedisAgainOnceItAnswers() throws Exception {
        try (Proxy proxy = new Proxy(6379); DistributedRedis redis = redis(proxy.port())) {
            assertEquals("PONG", redis.call("ping", jedis -> jedis.ping()));
            proxy.hang.set(true);
            assertThrows(DistributedRedis.Unavailable.class, () -> redis.call("ping", jedis -> jedis.ping()));
            proxy.hang.set(false);
            assertThrows(DistributedRedis.Unavailable.class, () -> redis.call("ping", jedis -> jedis.ping()),
                    "Not tried before the retry");

            clock.addAndGet(TimeUnit.SECONDS.toNanos(5));
            assertEquals("PONG", redis.call("ping", jedis -> jedis.ping()));
            assertFalse(redis.isUnavailable());
        }
    }

    /**
     * Every pooled connection in use is not an outage: the call that finds none fails alone.
     * <p>Requires a Redis instance on localhost:6379; runs only if REDIS_TEST_ENABLED is set.
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "REDIS_TEST_ENABLED", matches = "true")
    void aCallThatFindsNoFreePooledConnectionFailsAloneWithoutAnOutage() throws Exception {
        try (DistributedRedis redis = new DistributedRedis(new DistributedRateConfig(Map.of("enabled", true,
                "host", "127.0.0.1", "port", 6379, "timeoutMillis", 200, "poolMaxTotal", 1)), clock::get);
             var executor = Executors.newSingleThreadExecutor()) {
            var held = new java.util.concurrent.CountDownLatch(1);
            var release = new java.util.concurrent.CountDownLatch(1);
            var holder = executor.submit(() -> redis.call("hold", jedis -> {
                held.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
                return jedis.ping();
            }));
            assertTrue(held.await(5, TimeUnit.SECONDS));

            long started = System.nanoTime();
            assertThrows(DistributedRedis.Unavailable.class, () -> redis.call("ping", jedis -> jedis.ping()));
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 1000, "Bounded by the timeout");
            assertFalse(redis.isUnavailable(), "Redis answers, so it is not unavailable");

            release.countDown();
            assertEquals("PONG", holder.get(5, TimeUnit.SECONDS));
            assertEquals("PONG", redis.call("ping", jedis -> jedis.ping()), "Calls use Redis at once");
        }
    }

    /**
     * A hung Redis with idle pooled connections still costs a call one timeout.
     * <p>Requires a Redis instance on localhost:6379; runs only if REDIS_TEST_ENABLED is set.
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "REDIS_TEST_ENABLED", matches = "true")
    void idlePooledConnectionsDoNotEachWaitForAHungRedis() throws Exception {
        try (Proxy proxy = new Proxy(6379);
             DistributedRedis redis = new DistributedRedis(new DistributedRateConfig(Map.of("enabled", true,
                     "host", "127.0.0.1", "port", proxy.port(), "timeoutMillis", 200, "poolMaxTotal", 4)), clock::get);
             var executor = Executors.newFixedThreadPool(4)) {
            // Four calls at once leave four idle pooled connections.
            var calls = new java.util.ArrayList<java.util.concurrent.Future<String>>();
            for (int i = 0; i < 4; i++) {
                calls.add(executor.submit(() -> redis.call("ping", jedis -> {
                    Thread.sleep(100);
                    return jedis.ping();
                })));
            }
            for (var call : calls) {
                assertEquals("PONG", call.get(5, TimeUnit.SECONDS));
            }
            proxy.hang.set(true);
            long started = System.nanoTime();
            assertThrows(DistributedRedis.Unavailable.class, () -> redis.call("ping", jedis -> jedis.ping()));
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            assertTrue(elapsed < 650, "A few timeouts of 200 ms at most, not some per idle connection: " + elapsed);
            proxy.hang.set(false);
        }
    }

    /**
     * Accepts connections and never answers, as a hung Redis does.
     */
    private static final class HungServer implements AutoCloseable {
        private final ServerSocket server = new ServerSocket(0);
        private final List<Socket> sockets = new CopyOnWriteArrayList<>();
        final AtomicInteger accepted = new AtomicInteger();

        HungServer() throws IOException {
            Thread thread = new Thread(() -> {
                while (!server.isClosed()) {
                    try {
                        sockets.add(server.accept());
                        accepted.incrementAndGet();
                    } catch (IOException e) {
                        return;
                    }
                }
            });
            thread.setDaemon(true);
            thread.start();
        }

        int port() {
            return server.getLocalPort();
        }

        @Override
        public void close() throws IOException {
            server.close();
            for (Socket socket : sockets) {
                socket.close();
            }
        }
    }

    /**
     * Answers every command with a WRONGTYPE error, as Redis does for a key of another type, and
     * while hanging, answers nothing.
     */
    private static final class RefusingServer implements AutoCloseable {
        private final ServerSocket server = new ServerSocket(0);
        private final List<Socket> sockets = new CopyOnWriteArrayList<>();
        final AtomicInteger commands = new AtomicInteger();
        final AtomicBoolean hang = new AtomicBoolean();

        RefusingServer() throws IOException {
            Thread thread = new Thread(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket socket = server.accept();
                        sockets.add(socket);
                        Thread connection = new Thread(() -> answer(socket));
                        connection.setDaemon(true);
                        connection.start();
                    } catch (IOException e) {
                        return;
                    }
                }
            });
            thread.setDaemon(true);
            thread.start();
        }

        private void answer(Socket socket) {
            try (socket) {
                InputStream in = socket.getInputStream();
                OutputStream out = socket.getOutputStream();
                String line;
                while ((line = readLine(in)) != null) {
                    // A command is an array of bulk strings: *<count>, then $<length> and the bytes of each.
                    int count = Integer.parseInt(line.substring(1));
                    for (int i = 0; i < count; i++) {
                        int length = Integer.parseInt(readLine(in).substring(1));
                        in.readNBytes(length + 2);
                    }
                    commands.incrementAndGet();
                    if (!hang.get()) {
                        out.write("-WRONGTYPE Operation against a key holding the wrong kind of value\r\n"
                                .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                        out.flush();
                    }
                }
            } catch (IOException | RuntimeException ignored) {
                // The connection closed.
            }
        }

        private static String readLine(InputStream in) throws IOException {
            StringBuilder line = new StringBuilder();
            int read;
            while ((read = in.read()) != -1) {
                if (read == '\n') {
                    return line.toString().strip();
                }
                line.append((char) read);
            }
            return null;
        }

        int port() {
            return server.getLocalPort();
        }

        @Override
        public void close() throws IOException {
            server.close();
            for (Socket socket : sockets) {
                socket.close();
            }
        }
    }

    /**
     * A sentinel that names the master once released, and counts the connections that subscribe
     * to its fail-overs and those that end.
     */
    private static final class SlowSentinel implements AutoCloseable {
        private final ServerSocket server = new ServerSocket(0);
        private final List<Socket> sockets = new CopyOnWriteArrayList<>();
        final CountDownLatch asked = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger subscribed = new AtomicInteger();
        final AtomicInteger unsubscribed = new AtomicInteger();

        SlowSentinel() throws IOException {
            Thread thread = new Thread(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket socket = server.accept();
                        sockets.add(socket);
                        Thread connection = new Thread(() -> answer(socket));
                        connection.setDaemon(true);
                        connection.start();
                    } catch (IOException e) {
                        return;
                    }
                }
            });
            thread.setDaemon(true);
            thread.start();
        }

        private void answer(Socket socket) {
            boolean subscriber = false;
            try (socket) {
                InputStream in = socket.getInputStream();
                OutputStream out = socket.getOutputStream();
                String line;
                while ((line = RefusingServer.readLine(in)) != null) {
                    List<String> command = new java.util.ArrayList<>();
                    int count = Integer.parseInt(line.substring(1));
                    for (int i = 0; i < count; i++) {
                        int length = Integer.parseInt(RefusingServer.readLine(in).substring(1));
                        command.add(new String(in.readNBytes(length + 2), 0, length,
                                java.nio.charset.StandardCharsets.US_ASCII));
                    }
                    String reply = "+OK\r\n";
                    if (command.get(0).equalsIgnoreCase("SENTINEL")) {
                        asked.countDown();
                        if (!release.await(10, TimeUnit.SECONDS)) {
                            return;
                        }
                        reply = "*2\r\n$9\r\n127.0.0.1\r\n$1\r\n1\r\n";
                    } else if (command.get(0).equalsIgnoreCase("SUBSCRIBE")) {
                        subscriber = true;
                        subscribed.incrementAndGet();
                        reply = "*3\r\n$9\r\nsubscribe\r\n$" + command.get(1).length() + "\r\n" + command.get(1)
                                + "\r\n:1\r\n";
                    }
                    out.write(reply.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                    out.flush();
                }
            } catch (IOException | InterruptedException | RuntimeException ignored) {
                // The connection closed.
            } finally {
                if (subscriber) {
                    unsubscribed.incrementAndGet();
                }
            }
        }

        int port() {
            return server.getLocalPort();
        }

        @Override
        public void close() throws IOException {
            server.close();
            for (Socket socket : sockets) {
                socket.close();
            }
        }
    }

    /**
     * Forwards to a Redis, and while hanging, holds what it is sent.
     */
    private static final class Proxy implements AutoCloseable {
        private final ServerSocket server = new ServerSocket(0);
        private final List<Socket> sockets = new CopyOnWriteArrayList<>();
        final AtomicBoolean hang = new AtomicBoolean();

        Proxy(int target) throws IOException {
            Thread thread = new Thread(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket client = server.accept();
                        Socket upstream = new Socket("localhost", target);
                        sockets.add(client);
                        sockets.add(upstream);
                        pump(client.getInputStream(), upstream.getOutputStream());
                        pump(upstream.getInputStream(), client.getOutputStream());
                    } catch (IOException e) {
                        return;
                    }
                }
            });
            thread.setDaemon(true);
            thread.start();
        }

        private void pump(InputStream in, OutputStream out) {
            Thread thread = new Thread(() -> {
                byte[] buffer = new byte[8192];
                try {
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        while (hang.get()) {
                            Thread.sleep(10);
                        }
                        out.write(buffer, 0, read);
                        out.flush();
                    }
                } catch (IOException | InterruptedException ignored) {
                    // The connection closed.
                }
            });
            thread.setDaemon(true);
            thread.start();
        }

        int port() {
            return server.getLocalPort();
        }

        @Override
        public void close() throws IOException {
            server.close();
            for (Socket socket : sockets) {
                socket.close();
            }
        }
    }
}
