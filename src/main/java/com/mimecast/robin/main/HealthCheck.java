package com.mimecast.robin.main;

import com.google.gson.Gson;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * Checks a running server's health for container health checks ({@code --health}).
 *
 * <p>Reads only the API port from {@code server.json5}, without resolving secrets or initialising configuration, and
 * requests {@code /health} on the loopback address. The API endpoint always returns the short public body.
 */
public final class HealthCheck {
    static final String DEFAULT_CONFIG_DIR = "/usr/local/robin/cfg/";
    private static final int DEFAULT_API_PORT = 8090;
    private static final int TIMEOUT_MILLIS = 2000;

    private HealthCheck() {
    }

    /**
     * Runs the check.
     *
     * @param args Optional configuration directory; defaults to {@value #DEFAULT_CONFIG_DIR}.
     * @return Process exit code: 0 when the server is up, otherwise 1.
     */
    public static int run(String[] args) {
        Path config = Path.of(args.length > 0 ? args[0] : DEFAULT_CONFIG_DIR, "server.json5");
        try {
            return isUp(apiPort(config)) ? 0 : 1;
        } catch (IOException | RuntimeException e) {
            System.err.println("Health check failed: " + e.getMessage());
            return 1;
        }
    }

    /**
     * Reads the API port from a server configuration file.
     *
     * @param serverConfig Path to {@code server.json5}.
     * @return Configured API port, or the default when unset.
     * @throws IOException If the file cannot be read.
     */
    static int apiPort(Path serverConfig) throws IOException {
        Map<?, ?> server = new Gson().fromJson(Files.readString(serverConfig, StandardCharsets.UTF_8), Map.class);
        if (server != null && server.get("api") instanceof Map<?, ?> api && api.get("port") instanceof Number port) {
            return port.intValue();
        }
        return DEFAULT_API_PORT;
    }

    /**
     * Requests {@code /health} on the loopback address.
     *
     * @param port API port.
     * @return True if the server answered HTTP 200 with status UP.
     * @throws IOException If the request fails.
     */
    static boolean isUp(int port) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/health")
                .toURL().openConnection();
        connection.setConnectTimeout(TIMEOUT_MILLIS);
        connection.setReadTimeout(TIMEOUT_MILLIS);
        try {
            if (connection.getResponseCode() != 200) {
                return false;
            }
            String body = new String(connection.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return body.contains("\"status\":\"UP\"");
        } finally {
            connection.disconnect();
        }
    }
}
