package com.mimecast.robin.main;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class HealthCheckTest {
    @TempDir
    Path directory;
    private HttpServer server;
    private volatile int code;
    private volatile String body;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/health", exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(code, bytes.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        server.start();
        // JSON5 with comments and a secret reference the check must not try to resolve.
        Files.writeString(directory.resolve("server.json5"), """
                {
                  // Service settings.
                  hostname: "fixture.test",
                  api: {
                    port: %d,
                    authType: "basic",
                    authValue: "{$secret:HEALTH_CHECK_MISSING_SECRET}"
                  }
                }
                """.formatted(server.getAddress().getPort()));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void upServerPasses() {
        code = 200;
        body = "{\"status\":\"UP\",\"uptime\":\"0d 0h 0m 1s\"}";
        assertEquals(0, HealthCheck.run(new String[]{directory.toString()}));
    }

    @Test
    void unavailableOrNotUpServerFails() {
        code = 503;
        body = "{\"status\":\"DOWN\",\"uptime\":\"0d 0h 0m 1s\"}";
        assertEquals(1, HealthCheck.run(new String[]{directory.toString()}));
        code = 200;
        body = "{\"status\":\"STARTING\"}";
        assertEquals(1, HealthCheck.run(new String[]{directory.toString()}));
    }

    @Test
    void closedPortAndMissingConfigFail() throws Exception {
        int closed;
        try (ServerSocket socket = new ServerSocket(0)) {
            closed = socket.getLocalPort();
        }
        Files.writeString(directory.resolve("server.json5"), "{api:{port:" + closed + "}}");
        assertEquals(1, HealthCheck.run(new String[]{directory.toString()}));
        assertEquals(1, HealthCheck.run(new String[]{directory.resolve("missing").toString()}));
    }

    @Test
    void apiPortDefaultsWhenUnset() throws Exception {
        Files.writeString(directory.resolve("server.json5"), "{hostname:'fixture.test'}");
        assertEquals(8090, HealthCheck.apiPort(directory.resolve("server.json5")));
    }
}
