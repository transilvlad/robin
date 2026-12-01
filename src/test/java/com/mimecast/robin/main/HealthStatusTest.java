package com.mimecast.robin.main;

import com.google.gson.JsonParser;
import com.mimecast.robin.config.ConfigLoader;
import com.mimecast.robin.config.server.ListenerConfig;
import com.mimecast.robin.main.HealthStatus.State;
import com.mimecast.robin.smtp.SmtpListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
class HealthStatusTest {
    @TempDir
    Path directory;
    private final ExecutorService executor = Executors.newCachedThreadPool();

    @BeforeEach
    void config() throws Exception {
        Files.writeString(directory.resolve("server.json5"),
                "{hostname:'fixture.test',rbl:{enabled:false},blocklist:{enabled:false},geoip:{enabled:false}}");
        Config.initServer(directory.resolve("server.json5").toString());
    }

    @AfterEach
    void restore() throws Exception {
        executor.shutdownNow();
        HealthStatus.reset();
        ConfigLoader.load("src/test/resources/cfg/");
    }

    @Test
    void lifecycleFlagsTakePrecedence() {
        assertEquals(State.STARTING, HealthStatus.evaluate(false, false, List.of()));
        assertEquals(State.UP, HealthStatus.evaluate(true, false, List.of()));
        assertEquals(State.STOPPING, HealthStatus.evaluate(true, true, List.of()));
        assertEquals(State.STOPPING, HealthStatus.evaluate(false, true, List.of()));
    }

    @Test
    void reportsListenersFromPendingToListeningToShutDown() throws Exception {
        SmtpListener listener = listener(0);
        assertTrue(listener.isPending());
        assertEquals(State.STARTING, HealthStatus.evaluate(true, false, List.of(listener)));

        var serving = executor.submit(listener::listen);
        awaitListening(listener);
        assertFalse(listener.isPending());
        assertEquals(State.UP, HealthStatus.evaluate(true, false, List.of(listener)));

        listener.serverShutdown();
        serving.get();
        assertFalse(listener.isListening());
        assertEquals(State.DOWN, HealthStatus.evaluate(true, false, List.of(listener)));
    }

    @Test
    void failedBindIsDown() throws Exception {
        try (ServerSocket occupied = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            SmtpListener listener = listener(occupied.getLocalPort());
            executor.submit(listener::listen).get();
            assertFalse(listener.isPending());
            assertFalse(listener.isListening());
            assertEquals(State.DOWN, HealthStatus.evaluate(true, false, List.of(listener)));
        }
    }

    @Test
    void mapsStatesToHttpCodesAndPublicBody() {
        assertEquals(200, HealthStatus.httpCode(State.UP));
        for (State state : List.of(State.STARTING, State.DOWN, State.STOPPING)) {
            assertEquals(503, HealthStatus.httpCode(state));
        }
        var body = JsonParser.parseString(HealthStatus.json(State.DOWN)).getAsJsonObject();
        assertEquals(Set.of("status", "uptime"), body.keySet());
        assertEquals("DOWN", body.get("status").getAsString());
        assertTrue(body.get("uptime").getAsString().matches("\\d+d \\d+h \\d+m \\d+s"));
    }

    private static SmtpListener listener(int port) {
        return new SmtpListener(port, "127.0.0.1",
                new ListenerConfig(Map.of("minimumPoolSize", 1L, "maximumPoolSize", 1L, "dosProtectionEnabled", false)),
                false, false);
    }

    private static void awaitListening(SmtpListener listener) {
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            while (!listener.isListening()) {
                Thread.sleep(10);
            }
        });
    }
}
