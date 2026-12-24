package com.mimecast.robin.smtp;

import com.mimecast.robin.config.ConfigLoader;
import com.mimecast.robin.config.server.ListenerConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.smtp.connection.LogCapture;
import com.mimecast.robin.smtp.security.ConnectionStore;
import com.mimecast.robin.smtp.security.ConnectionTracker;
import com.mimecast.robin.smtp.security.LocalConnectionStore;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
class SmtpListenerTest {
    @TempDir
    Path directory;

    @Test
    void saturatedWorkerDoesNotRunSessionOnAcceptorAndListenerRecovers() throws Exception {
        Files.writeString(directory.resolve("server.json5"),
                "{hostname:'fixture.test',rbl:{enabled:false},blocklist:{enabled:false},geoip:{enabled:false}}");
        Config.initServer(directory.resolve("server.json5").toString());
        var config = new ListenerConfig(Map.of("minimumPoolSize", 1L, "maximumPoolSize", 1L,
                "dosProtectionEnabled", false));
        var listener = new SmtpListener(0, "127.0.0.1", config, false, false);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var serving = executor.submit(listener::listen);
            try {
                assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                    while (listener.getListener() == null) {
                        Thread.sleep(10);
                    }
                });
                int port = listener.getListener().getLocalPort();
                try (Socket occupied = new Socket("127.0.0.1", port)) {
                    occupied.setSoTimeout(3000);
                    assertTrue(new BufferedReader(new InputStreamReader(occupied.getInputStream(),
                            StandardCharsets.US_ASCII)).readLine().startsWith("220"));
                    try (Socket rejected = new Socket("127.0.0.1", port)) {
                        rejected.setSoTimeout(3000);
                        assertEquals(SmtpResponses.TOO_BUSY_421, new BufferedReader(new InputStreamReader(
                                rejected.getInputStream(), StandardCharsets.US_ASCII)).readLine());
                    }
                    assertEquals(1, listener.getActiveThreads());
                }
                assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                    while (listener.getActiveThreads() != 0) {
                        Thread.sleep(10);
                    }
                });
                try (Socket recovered = new Socket("127.0.0.1", port)) {
                    recovered.setSoTimeout(3000);
                    assertTrue(new BufferedReader(new InputStreamReader(recovered.getInputStream(),
                            StandardCharsets.US_ASCII)).readLine().startsWith("220"));
                }
            } finally {
                listener.serverShutdown();
                serving.get();
            }
        } finally {
            ConfigLoader.load("src/test/resources/cfg/");
        }
    }

    @Test
    void shutdownWaitsForOpenSessionsAndClosesThoseThatOutlastIt() throws Exception {
        Files.writeString(directory.resolve("server.json5"),
                "{hostname:'fixture.test',rbl:{enabled:false},blocklist:{enabled:false},geoip:{enabled:false}}");
        Config.initServer(directory.resolve("server.json5").toString());
        var config = new ListenerConfig(Map.of("minimumPoolSize", 1L, "maximumPoolSize", 4L,
                "dosProtectionEnabled", false));
        var listener = new SmtpListener(0, "127.0.0.1", config, false, false);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var serving = executor.submit(listener::listen);
            try {
                assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                    while (listener.getListener() == null) {
                        Thread.sleep(10);
                    }
                });
                int port = listener.getListener().getLocalPort();
                try (Socket finishing = new Socket("127.0.0.1", port);
                     Socket idle = new Socket("127.0.0.1", port)) {
                    finishing.setSoTimeout(3000);
                    idle.setSoTimeout(3000);
                    var finishingReader = new BufferedReader(new InputStreamReader(finishing.getInputStream(),
                            StandardCharsets.US_ASCII));
                    assertTrue(finishingReader.readLine().startsWith("220"));
                    assertTrue(new BufferedReader(new InputStreamReader(idle.getInputStream(),
                            StandardCharsets.US_ASCII)).readLine().startsWith("220"));

                    listener.serverShutdown();
                    assertFalse(listener.awaitSessions(200), "Open sessions outlive the listener");

                    finishing.getOutputStream().write("QUIT\r\n".getBytes(StandardCharsets.US_ASCII));
                    assertTrue(finishingReader.readLine().startsWith("221"), "A session keeps working after shutdown");
                    assertFalse(listener.awaitSessions(200), "The idle session is still open");

                    assertEquals(1, listener.closeSessions());
                    assertTrue(listener.awaitSessions(3000));
                    assertEquals(-1, idle.getInputStream().read(), "The idle session was closed");
                }
            } finally {
                listener.serverShutdown();
                serving.get();
            }
        } finally {
            ConfigLoader.load("src/test/resources/cfg/");
        }
    }

    @Test
    void aListenerThatNeverShutDownHasNoSessionsToWaitFor() throws Exception {
        var listener = new SmtpListener(0, "127.0.0.1", new ListenerConfig(Map.of()), false, false);
        assertTrue(listener.awaitSessions(5000));
    }

    @Test
    void limitsApplyToTheClientATrustedBalancerNames() throws Exception {
        withListener(new LocalConnectionStore(), Map.of("maxConnectionsPerIp", 1L,
                "proxyProtocolTrusted", List.of("127.0.0.1")), port -> {
            try (Socket first = proxied(port, "PROXY TCP4 203.0.113.7 127.0.0.1 51000 25")) {
                // Served before the client's second connection arrives.
                assertTrue(firstLine(first).startsWith("220"));
                try (Socket sameClient = proxied(port, "PROXY TCP4 203.0.113.7 127.0.0.1 51001 25");
                     Socket otherClient = proxied(port, "PROXY TCP4 203.0.113.8 127.0.0.1 51002 25");
                     Socket noHeader = new Socket("127.0.0.1", port)) {
                    assertNull(firstLine(sameClient), "The client already has its one connection");
                    assertTrue(firstLine(otherClient).startsWith("220"), "Another client behind the same balancer");
                    noHeader.getOutputStream().write("EHLO client\r\n".getBytes(StandardCharsets.US_ASCII));
                    assertNull(firstLine(noHeader), "A trusted balancer must send the header");
                }
            }
        });
    }

    @Test
    void aRefusedClientIsLoggedByItsAddressBesideThePrefixItIsCountedUnder() throws Exception {
        try (LogCapture logs = new LogCapture(SmtpListener.class).anyThread()) {
            withListener(new LocalConnectionStore(), Map.of("maxConnectionsPerIp", 1L,
                    "proxyProtocolTrusted", List.of("127.0.0.1")), "ipv6PrefixLength:64", port -> {
                try (Socket first = proxied(port, "PROXY TCP6 2001:db8:1:2::7 ::1 51000 25")) {
                    assertTrue(firstLine(first).startsWith("220"));
                    try (Socket neighbour = proxied(port, "PROXY TCP6 2001:db8:1:2::8 ::1 51001 25")) {
                        assertNull(firstLine(neighbour), "The prefix already has its one connection");
                    }
                }
            });

            assertTrue(logs.getLog().contains("Rejecting connection from 2001:db8:1:2:0:0:0:8 (2001:db8:1:2::/64): "),
                    logs.getLog());
        }
    }

    @Test
    void aTrustedBalancersOwnConnectionsAreNotHeldToTheLimits() throws Exception {
        withListener(new LocalConnectionStore(), Map.of("maxConnectionsPerIp", 1L, "maxConnectionsPerWindow", 2L,
                "proxyProtocolTrusted", List.of("127.0.0.1")), port -> {
            // A health check names no client, and more of them arrive in a window than a client may connect.
            for (int i = 0; i < 5; i++) {
                try (Socket check = proxied(port, "PROXY UNKNOWN")) {
                    assertTrue(firstLine(check).startsWith("220"), "Health check " + i);
                }
            }
        });
    }

    @Test
    void aBalancerThatIsNotTrustedIsServedAsTheClient() throws Exception {
        withListener(new LocalConnectionStore(), Map.of("proxyProtocolTrusted", List.of("192.0.2.1")), port -> {
            try (Socket direct = new Socket("127.0.0.1", port)) {
                assertTrue(firstLine(direct).startsWith("220"));
            }
        });
    }

    private static Socket proxied(int port, String header) throws IOException {
        Socket socket = new Socket("127.0.0.1", port);
        socket.getOutputStream().write((header + "\r\n").getBytes(StandardCharsets.US_ASCII));
        return socket;
    }

    private static String firstLine(Socket socket) throws IOException {
        socket.setSoTimeout(5000);
        try {
            return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII)).readLine();
        } catch (java.net.SocketException e) {
            return null; // Closed by the listener.
        }
    }

    @Test
    void aSlowConnectionStoreDoesNotHoldUpConnectionsFromOtherAddresses() throws Exception {
        // Addresses whose hashes are equal modulo 64, so a lock per hash bucket would admit them one at a time.
        List<String> addresses = new ArrayList<>();
        for (int i = 2; addresses.size() < 8; i++) {
            String address = "127.0." + (i / 256) + "." + (i % 256);
            if (Math.floorMod(address.hashCode(), 64) == Math.floorMod("127.0.0.2".hashCode(), 64)) {
                addresses.add(address);
            }
        }
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
             Socket probe = new Socket()) {
            probe.bind(new InetSocketAddress(addresses.getLast(), 0));
            probe.connect(server.getLocalSocketAddress(), 1000);
        } catch (IOException e) {
            Assumptions.abort("This platform cannot connect from " + addresses.getLast());
        }
        // Each limit check takes as long as a hung Redis's timeout, adaptive limits' included.
        withListener(new SlowStore(500), Map.of("maxConnectionsPerIp", 100L), "adaptiveRate:{enabled:true}", port -> {
            try (var executor = Executors.newFixedThreadPool(8)) {
                List<Future<String>> greetings = new ArrayList<>();
                for (String address : addresses) {
                    greetings.add(executor.submit(() -> greeting(address, port)));
                }
                // Checked one after another, as the accept loop did, the last would wait 8 x 1.5 seconds.
                for (Future<String> greeting : greetings) {
                    assertTrue(greeting.get(5, TimeUnit.SECONDS).startsWith("220"));
                }
            }
        });
    }

    @Test
    void thePerIpLimitHoldsWhenConnectionsArriveTogether() throws Exception {
        withListener(new SlowStore(100), Map.of("maxConnectionsPerIp", 3L), port -> {
            List<Socket> sockets = new ArrayList<>();
            try (var executor = Executors.newFixedThreadPool(12)) {
                List<Future<Socket>> opened = new ArrayList<>();
                for (int i = 0; i < 12; i++) {
                    opened.add(executor.submit(() -> new Socket("127.0.0.1", port)));
                }
                for (Future<Socket> socket : opened) {
                    sockets.add(socket.get(5, TimeUnit.SECONDS));
                }
                int greeted = 0;
                for (Socket socket : sockets) {
                    socket.setSoTimeout(5000);
                    String line = new BufferedReader(new InputStreamReader(socket.getInputStream(),
                            StandardCharsets.US_ASCII)).readLine();
                    if (line != null && line.startsWith("220")) {
                        greeted++;
                    }
                }
                assertEquals(3, greeted, "Greeted of 12 with a limit of 3");
            } finally {
                for (Socket socket : sockets) {
                    socket.close();
                }
            }
        });
    }

    @Test
    void thePerIpLimitsHoldWithOtherNodesConnectionsWhenConnectionsArriveTogether() throws Exception {
        Files.writeString(directory.resolve("server.json5"),
                "{hostname:'fixture.test',rbl:{enabled:false},blocklist:{enabled:false},geoip:{enabled:false}}");
        Config.initServer(directory.resolve("server.json5").toString());
        var config = new ListenerConfig(Map.of("dosProtectionEnabled", true, "maxTotalConnections", 100L,
                "maxConnectionsPerIp", 3L, "maxConnectionsPerWindow", 1000L));
        var listener = new SmtpListener(0, "127.0.0.1", config, false, false);
        // Other nodes hold two connections from the address, so this node may admit one more.
        ConnectionTracker.setStore(new LateReplyStore(100) {
            @Override
            public int getActiveConnections(String ipAddress) {
                return super.getActiveConnections(ipAddress) + 2;
            }
        });
        try (var executor = Executors.newFixedThreadPool(12)) {
            List<Future<Boolean>> admitted = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                admitted.add(executor.submit(() -> listener.admitConnection(new Socket(), "10.0.0.1", "10.0.0.1", false, config)));
            }
            int count = 0;
            for (Future<Boolean> admission : admitted) {
                count += admission.get(10, TimeUnit.SECONDS) ? 1 : 0;
            }
            assertEquals(1, count, "Admitted of 12 with 2 of 3 taken on other nodes");
        } finally {
            ConnectionTracker.setStore(new LocalConnectionStore());
            ConfigLoader.load("src/test/resources/cfg/");
        }
    }

    @Test
    void connectionsPastTheLimitOnThisNodeAreRejectedWithoutWaitingForAWorker() throws Exception {
        // Each limit check takes as long as a slow Redis.
        withListener(new SlowStore(300), Map.of("maxConnectionsPerIp", 2L), port -> {
            List<Socket> held = new ArrayList<>();
            try {
                for (int i = 0; i < 2; i++) {
                    Socket socket = new Socket("127.0.0.1", port);
                    socket.setSoTimeout(5000);
                    held.add(socket);
                    assertTrue(new BufferedReader(new InputStreamReader(socket.getInputStream(),
                            StandardCharsets.US_ASCII)).readLine().startsWith("220"));
                }
                long started = System.nanoTime();
                for (int i = 0; i < 10; i++) {
                    try (Socket rejected = new Socket("127.0.0.1", port)) {
                        rejected.setSoTimeout(5000);
                        assertEquals(-1, rejected.getInputStream().read());
                    }
                }
                long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                assertTrue(elapsed < 1500, "Rejected without the slow checks: " + elapsed + " ms");
            } finally {
                for (Socket socket : held) {
                    socket.close();
                }
            }
        });
    }

    @Test
    void perIpLimitsThatAreOffStayOffForAGeoIpLimitedClient() {
        ConnectionTracker.setStore(new LocalConnectionStore());
        var config = new ListenerConfig(Map.of("maxTotalConnections", 100L, "maxConnectionsPerIp", 0L,
                "maxConnectionsPerWindow", 0L));
        var listener = new SmtpListener(0, "127.0.0.1", config, false, false);
        try {
            assertTrue(listener.admitConnection(new Socket(), "10.0.0.1", "10.0.0.1", true, config));
            assertTrue(listener.admitConnection(new Socket(), "10.0.0.1", "10.0.0.1", true, config));
        } finally {
            ConnectionTracker.setStore(new LocalConnectionStore());
        }
    }

    @Test
    void connectionsPastTheGlobalLimitAreToldTheNodeIsBusy() throws Exception {
        withListener(new LocalConnectionStore(), Map.of("maxTotalConnections", 1L), port -> {
            try (Socket held = new Socket("127.0.0.1", port)) {
                held.setSoTimeout(5000);
                assertTrue(new BufferedReader(new InputStreamReader(held.getInputStream(),
                        StandardCharsets.US_ASCII)).readLine().startsWith("220"));
                try (Socket rejected = new Socket("127.0.0.1", port)) {
                    rejected.setSoTimeout(5000);
                    assertEquals(SmtpResponses.TOO_BUSY_421, new BufferedReader(new InputStreamReader(
                            rejected.getInputStream(), StandardCharsets.US_ASCII)).readLine());
                }
            }
        });
    }

    @Test
    void theGlobalLimitHoldsWhenConnectionsFromManyAddressesArriveTogether() throws Exception {
        Files.writeString(directory.resolve("server.json5"),
                "{hostname:'fixture.test',rbl:{enabled:false},blocklist:{enabled:false},geoip:{enabled:false}}");
        Config.initServer(directory.resolve("server.json5").toString());
        var config = new ListenerConfig(Map.of("dosProtectionEnabled", true, "maxTotalConnections", 3L,
                "maxConnectionsPerIp", 100L, "maxConnectionsPerWindow", 1000L));
        var listener = new SmtpListener(0, "127.0.0.1", config, false, false);
        ConnectionTracker.setStore(new LateReplyStore(100));
        try (var executor = Executors.newFixedThreadPool(12)) {
            List<Future<Boolean>> admitted = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                String address = "10.0.0." + i;
                admitted.add(executor.submit(() -> listener.admitConnection(new Socket(), address, address, false, config)));
            }
            int count = 0;
            for (Future<Boolean> admission : admitted) {
                count += admission.get(10, TimeUnit.SECONDS) ? 1 : 0;
            }
            assertEquals(3, count, "Admitted of 12 with a limit of 3");
            assertEquals(3, ConnectionTracker.getNodeActiveConnections());
        } finally {
            ConnectionTracker.setStore(new LocalConnectionStore());
            ConfigLoader.load("src/test/resources/cfg/");
        }
    }

    @Test
    void tricklingClientsHoldingEveryWorkerAreCutShortByTheStressTimeout() throws Exception {
        // Two workers but room for a thousand connections: the busy pool alone puts the listener under stress.
        // At 50% one busy worker is stress, so the second trickler is still cut once the first is gone.
        withListener(new LocalConnectionStore(), Map.of("maximumPoolSize", 2L, "maxTotalConnections", 1000L,
                "maxConnectionsPerIp", 100L, "stressCommandTimeoutSeconds", 1L,
                "stressThresholdPercent", 50L), port -> {
            List<Socket> held = new ArrayList<>();
            try (var tricklers = Executors.newVirtualThreadPerTaskExecutor()) {
                try {
                    List<BufferedReader> readers = new ArrayList<>();
                    for (int i = 0; i < 2; i++) {
                        Socket socket = new Socket("127.0.0.1", port);
                        socket.setSoTimeout(10_000);
                        held.add(socket);
                        BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(),
                                StandardCharsets.US_ASCII));
                        assertTrue(reader.readLine().startsWith("220"));
                        readers.add(reader);
                        // One byte every 200 ms, never ending the line.
                        tricklers.submit(() -> {
                            for (int b = 0; b < 100; b++) {
                                socket.getOutputStream().write('x');
                                Thread.sleep(200);
                            }
                            return null;
                        });
                    }
                    for (BufferedReader reader : readers) {
                        assertEquals(SmtpResponses.TIMEOUT_421, reader.readLine());
                    }
                } finally {
                    // Stops the tricklers.
                    for (Socket socket : held) {
                        socket.close();
                    }
                }
            }
        });
    }

    @Test
    void aPoolSmallerThanTheConnectionLimitIsWarnedAbout() {
        String warning = SmtpListener.poolWarning(new ListenerConfig(Map.of("maximumPoolSize", 20L,
                "maxTotalConnections", 100L)), 25);
        assertNotNull(warning);
        assertTrue(warning.contains("maximumPoolSize 20 below maxTotalConnections 100"), warning);

        assertNull(SmtpListener.poolWarning(new ListenerConfig(Map.of("maximumPoolSize", 100L,
                "maxTotalConnections", 100L)), 25));
        assertNull(SmtpListener.poolWarning(new ListenerConfig(Map.of("maximumPoolSize", 20L,
                "maxTotalConnections", 100L, "dosProtectionEnabled", false)), 25));
    }

    @Test
    void failedAcceptDoesNotStopListener() throws Exception {
        Files.writeString(directory.resolve("server.json5"),
                "{hostname:'fixture.test',rbl:{enabled:false},blocklist:{enabled:false},geoip:{enabled:false}}");
        Config.initServer(directory.resolve("server.json5").toString());
        var config = new ListenerConfig(Map.of("dosProtectionEnabled", false));
        var failures = new AtomicInteger();
        var listener = new SmtpListener(0, "127.0.0.1", config, false, false) {
            @Override
            ServerSocket openServerSocket() throws IOException {
                return new ServerSocket(0, 25, InetAddress.getByName("127.0.0.1")) {
                    @Override
                    public Socket accept() throws IOException {
                        if (failures.incrementAndGet() <= 5) {
                            throw new IOException("Too many open files");
                        }
                        return super.accept();
                    }
                };
            }
        };
        Logger logger = (Logger) LogManager.getLogger(SmtpListener.class);
        List<String> errors = new CopyOnWriteArrayList<>();
        AbstractAppender appender = new AbstractAppender("smtp-listener-accept-test", null, null,
                true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                if (event.getLevel() == Level.ERROR && event.getMessage().getFormattedMessage().startsWith("Error accepting")) {
                    errors.add(event.getMessage().getFormattedMessage());
                }
            }
        };
        Level previousLevel = logger.getLevel();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.INFO);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var serving = executor.submit(listener::listen);
            try {
                waitForBind(listener);
                assertTrue(greeting("127.0.0.1", listener.getListener().getLocalPort()).startsWith("220"));
                assertTrue(failures.get() > 5);
                assertTrue(listener.isListening());
                // An outage such as running out of file descriptors is logged once, not on every retry.
                assertEquals(1, errors.size(), errors.toString());
            } finally {
                listener.serverShutdown();
                serving.get();
            }
        } finally {
            logger.removeAppender(appender);
            logger.setLevel(previousLevel);
            appender.stop();
            ConfigLoader.load("src/test/resources/cfg/");
        }
    }

    @Test
    void admissionFailureClosesOnlyThatClient() throws Exception {
        // A non-boolean enabled flag makes the GeoIP check throw.
        Files.writeString(directory.resolve("server.json5"),
                "{hostname:'fixture.test',rbl:{enabled:false},blocklist:{enabled:false},geoip:{enabled:'yes'}}");
        Config.initServer(directory.resolve("server.json5").toString());
        var config = new ListenerConfig(Map.of("dosProtectionEnabled", false));
        var listener = new SmtpListener(0, "127.0.0.1", config, false, false);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var serving = executor.submit(listener::listen);
            try {
                waitForBind(listener);
                int port = listener.getListener().getLocalPort();
                try (Socket dropped = new Socket("127.0.0.1", port)) {
                    dropped.setSoTimeout(3000);
                    assertEquals(-1, dropped.getInputStream().read());
                }
                assertTrue(listener.isListening());

                Files.writeString(directory.resolve("server.json5"),
                        "{hostname:'fixture.test',rbl:{enabled:false},blocklist:{enabled:false},geoip:{enabled:false}}");
                Config.initServer(directory.resolve("server.json5").toString());
                assertTrue(greeting("127.0.0.1", port).startsWith("220"));
            } finally {
                listener.serverShutdown();
                serving.get();
            }
        } finally {
            ConfigLoader.load("src/test/resources/cfg/");
        }
    }

    @Test
    void aFailureCheckingLimitsOnAWorkerClosesOnlyThatClient() throws Exception {
        AtomicBoolean failing = new AtomicBoolean(true);
        withListener(new LocalConnectionStore() {
            @Override
            public void recordConnection(String ipAddress) {
                if (failing.get()) {
                    throw new IllegalStateException("Connection store failed");
                }
                super.recordConnection(ipAddress);
            }
        }, Map.of(), port -> {
            try (Socket dropped = new Socket("127.0.0.1", port)) {
                dropped.setSoTimeout(3000);
                assertEquals(-1, dropped.getInputStream().read());
            }

            failing.set(false);
            assertTrue(greeting("127.0.0.1", port).startsWith("220"));
        });
    }

    @Test
    void aWorkerThatCannotBeStartedRefusesOnlyThatClient() throws Exception {
        Files.writeString(directory.resolve("server.json5"),
                "{hostname:'fixture.test',rbl:{enabled:false},blocklist:{enabled:false},geoip:{enabled:false}}");
        Config.initServer(directory.resolve("server.json5").toString());
        var listener = new SmtpListener(0, "127.0.0.1", new ListenerConfig(Map.of("dosProtectionEnabled", false)),
                false, false);
        Field field = SmtpListener.class.getDeclaredField("executor");
        field.setAccessible(true);
        ThreadPoolExecutor workers = (ThreadPoolExecutor) field.get(listener);
        ThreadFactory threads = workers.getThreadFactory();
        var starts = new AtomicInteger();
        // As a JVM at its container's process limit fails to start a thread.
        workers.setThreadFactory(task -> {
            if (starts.getAndIncrement() == 0) {
                throw new OutOfMemoryError("unable to create native thread");
            }
            return threads.newThread(task);
        });
        try (var executor = Executors.newSingleThreadExecutor()) {
            var serving = executor.submit(listener::listen);
            try {
                waitForBind(listener);
                int port = listener.getListener().getLocalPort();
                assertEquals(SmtpResponses.TOO_BUSY_421, greeting("127.0.0.1", port));
                assertTrue(listener.isListening());
                assertTrue(greeting("127.0.0.1", port).startsWith("220"));
            } finally {
                listener.serverShutdown();
                serving.get();
            }
        } finally {
            ConfigLoader.load("src/test/resources/cfg/");
        }
    }

    private static void waitForBind(SmtpListener listener) {
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            while (listener.getListener() == null) {
                Thread.sleep(10);
            }
        });
    }

    private interface PortTest {
        void run(int port) throws Exception;
    }

    private void withListener(ConnectionStore store, Map<String, Object> limits, PortTest test) throws Exception {
        withListener(store, limits, "", test);
    }

    /**
     * @param server Further server settings, such as {@code adaptiveRate:{enabled:true}}.
     */
    private void withListener(ConnectionStore store, Map<String, Object> limits, String server, PortTest test)
            throws Exception {
        Files.writeString(directory.resolve("server.json5"),
                "{hostname:'fixture.test',rbl:{enabled:false},blocklist:{enabled:false},geoip:{enabled:false}"
                        + (server.isEmpty() ? "" : "," + server) + "}");
        Config.initServer(directory.resolve("server.json5").toString());
        Map<String, Object> settings = new HashMap<>(Map.of("minimumPoolSize", 1L, "maximumPoolSize", 16L,
                "dosProtectionEnabled", true, "maxTotalConnections", 100L, "maxConnectionsPerWindow", 1000L));
        settings.putAll(limits);
        var listener = new SmtpListener(0, "127.0.0.1", new ListenerConfig(settings), false, false);
        ConnectionTracker.setStore(store);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var serving = executor.submit(listener::listen);
            try {
                assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                    while (listener.getListener() == null) {
                        Thread.sleep(10);
                    }
                });
                test.run(listener.getListener().getLocalPort());
            } finally {
                listener.serverShutdown();
                serving.get();
            }
        } finally {
            ConnectionTracker.setStore(new LocalConnectionStore());
            ConfigLoader.load("src/test/resources/cfg/");
        }
    }

    private static String greeting(String address, int port) throws Exception {
        try (Socket socket = new Socket()) {
            socket.bind(new InetSocketAddress(address, 0));
            socket.connect(new InetSocketAddress("127.0.0.1", port), 5000);
            socket.setSoTimeout(5000);
            return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII))
                    .readLine();
        }
    }

    /**
     * Counts connections in process, and answers each count as it was when asked, a while later,
     * as Redis does over a slow network.
     */
    private static class LateReplyStore extends LocalConnectionStore {
        private final long delayMillis;

        LateReplyStore(long delayMillis) {
            this.delayMillis = delayMillis;
        }

        private int late(int count) {
            try {
                Thread.sleep(delayMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return count;
        }

        @Override
        public int getActiveConnections(String ipAddress) {
            return late(super.getActiveConnections(ipAddress));
        }

        @Override
        public int getNodeActiveConnections() {
            return late(super.getNodeActiveConnections());
        }

        @Override
        public int getRecentConnectionCount(String ipAddress, int windowSeconds) {
            return late(super.getRecentConnectionCount(ipAddress, windowSeconds));
        }
    }

    /**
     * Counts connections in process, and takes a while to answer each count, as a slow Redis does.
     */
    private static final class SlowStore extends LocalConnectionStore {
        private final long delayMillis;

        SlowStore(long delayMillis) {
            this.delayMillis = delayMillis;
        }

        private void pause() {
            try {
                Thread.sleep(delayMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public int getActiveConnections(String ipAddress) {
            pause();
            return super.getActiveConnections(ipAddress);
        }

        @Override
        public int getNodeActiveConnections() {
            pause();
            return super.getNodeActiveConnections();
        }

        @Override
        public int getRecentConnectionCount(String ipAddress, int windowSeconds) {
            pause();
            return super.getRecentConnectionCount(ipAddress, windowSeconds);
        }
    }
}
