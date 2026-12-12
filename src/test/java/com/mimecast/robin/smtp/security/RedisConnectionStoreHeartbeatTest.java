package com.mimecast.robin.smtp.security;

import com.mimecast.robin.config.server.DistributedRateConfig;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The heartbeat against writes of the same counts stored in another order than they were made,
 * through a Redis that can hold one connection's commands while another's are stored.
 */
class RedisConnectionStoreHeartbeatTest {

    @Test
    void aStaleHeartbeatCountStoredAfterTheLastDisconnectionIsRemovedByTheNextHeartbeat() throws Exception {
        try (FakeRedis redis = new FakeRedis(); var executor = Executors.newSingleThreadExecutor()) {
            RedisConnectionStore store = new RedisConnectionStore(new DistributedRateConfig(Map.of("enabled", true,
                    "host", "127.0.0.1", "port", redis.port(), "keyPrefix", "test:", "timeoutMillis", 5000)));
            try {
                store.recordConnection("10.0.0.1");
                assertEquals(Map.of(redis.node(), "1"), redis.hash("test:connections:10.0.0.1"));

                // The heartbeat writes the count of 1, and is held before Redis stores it.
                redis.holdNextHeartbeat();
                var beat = executor.submit(store::beat);
                assertTrue(redis.held.await(5, TimeUnit.SECONDS));
                // The connection closes and its write is stored first.
                store.recordDisconnection("10.0.0.1");
                assertTrue(redis.hash("test:connections:10.0.0.1").isEmpty());
                redis.release.countDown();
                beat.get(5, TimeUnit.SECONDS);
                assertEquals(Map.of(redis.node(), "1"), redis.hash("test:connections:10.0.0.1"),
                        "The stale count is stored last");

                store.beat();
                assertTrue(redis.hash("test:connections:10.0.0.1").isEmpty(), "The next heartbeat removes it");
                redis.commands.clear();
                store.beat();
                assertFalse(redis.commands.contains("HDEL test:connections:10.0.0.1"),
                        "Once removed with no write running, the IP is no longer written");
            } finally {
                store.shutdown();
            }
        }
    }

    @Test
    void anUnexpectedHeartbeatFailureIsLoggedAsAnErrorAndTheHeartbeatGoesOn() {
        DistributedRateConfig config = new DistributedRateConfig(Map.of("enabled", true, "host", "127.0.0.1",
                "port", 1, "leaseSeconds", 3));
        var failing = new AtomicBoolean();
        var calls = new AtomicInteger();
        DistributedRedis redis = new DistributedRedis(config) {
            @Override
            public <T> T call(String operation, Call<T> call) {
                calls.incrementAndGet();
                if (failing.get()) throw new IllegalStateException("unexpected");
                return null;
            }
        };
        RedisConnectionStore store = new RedisConnectionStore(config, redis);
        try {
            failing.set(true);
            List<LogEvent> logged = new CopyOnWriteArrayList<>();
            Logger logger = (Logger) LogManager.getLogger(RedisConnectionStore.class);
            AbstractAppender appender = new AbstractAppender("heartbeat-test", null, null, true, Property.EMPTY_ARRAY) {
                @Override
                public void append(LogEvent event) {
                    logged.add(event.toImmutable());
                }
            };
            Level previousLevel = logger.getLevel();
            appender.start();
            logger.addAppender(appender);
            // Other tests turn logging off.
            logger.setLevel(Level.ERROR);
            try {
                assertDoesNotThrow(store::beat);
            } finally {
                logger.removeAppender(appender);
                logger.setLevel(previousLevel);
                appender.stop();
            }
            assertTrue(logged.stream().anyMatch(event -> event.getLevel().isMoreSpecificThan(Level.WARN)
                    && event.getThrown() instanceof IllegalStateException), "Logged with the exception");

            // The scheduled heartbeat, every second, still runs after failing.
            int before = calls.get();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (calls.get() < before + 2 && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertTrue(calls.get() >= before + 2, "The heartbeat goes on");
        } finally {
            failing.set(false);
            store.shutdown();
        }
    }

    /**
     * Stores hash fields, answers other commands with OK, and can hold the connection of the next
     * heartbeat before storing its commands.
     */
    private static final class FakeRedis implements AutoCloseable {
        private final ServerSocket server = new ServerSocket(0);
        private final List<Socket> sockets = new CopyOnWriteArrayList<>();
        private final Map<String, Map<String, String>> hashes = new ConcurrentHashMap<>();
        final List<String> commands = new CopyOnWriteArrayList<>();
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        private volatile boolean hold;
        private volatile String node;

        FakeRedis() throws IOException {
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

        void holdNextHeartbeat() {
            hold = true;
        }

        String node() {
            return node;
        }

        Map<String, String> hash(String key) {
            return Map.copyOf(hashes.getOrDefault(key, Map.of()));
        }

        private void answer(Socket socket) {
            try (socket) {
                InputStream in = socket.getInputStream();
                OutputStream out = socket.getOutputStream();
                String line;
                while ((line = readLine(in)) != null) {
                    // A command is an array of bulk strings: *<count>, then $<length> and the bytes of each.
                    int count = Integer.parseInt(line.substring(1));
                    List<String> args = new ArrayList<>();
                    for (int i = 0; i < count; i++) {
                        int length = Integer.parseInt(readLine(in).substring(1));
                        args.add(new String(in.readNBytes(length), StandardCharsets.UTF_8));
                        in.readNBytes(2);
                    }
                    out.write(execute(args).getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
            } catch (IOException | RuntimeException | InterruptedException ignored) {
                // The connection closed.
            }
        }

        private String execute(List<String> args) throws InterruptedException {
            String command = args.getFirst().toUpperCase();
            if (command.equals("SETEX") && hold) {
                hold = false;
                held.countDown();
                assertTrue(release.await(10, TimeUnit.SECONDS));
            }
            commands.add(command + (args.size() > 1 ? " " + args.get(1) : ""));
            switch (command) {
                case "SETEX" -> node = args.get(1).substring(args.get(1).lastIndexOf(':') + 1);
                case "HSET" -> hashes.computeIfAbsent(args.get(1), key -> new ConcurrentHashMap<>())
                        .put(args.get(2), args.get(3));
                case "HDEL" -> hashes.getOrDefault(args.get(1), new ConcurrentHashMap<>()).remove(args.get(2));
                default -> {
                    // Stored or not, the store only needs an answer.
                }
            }
            return command.startsWith("H") || command.equals("EXPIRE") || command.equals("ZADD")
                    || command.equals("DEL") ? ":1\r\n" : "+OK\r\n";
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
            release.countDown();
            server.close();
            for (Socket socket : sockets) {
                socket.close();
            }
        }
    }
}
