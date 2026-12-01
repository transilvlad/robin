package com.mimecast.robin.endpoints;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mimecast.robin.config.ConfigLoader;
import com.mimecast.robin.config.server.EndpointConfig;
import com.mimecast.robin.main.HealthStatusTestSupport;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
class HealthEndpointTest {
    private final HttpClient client = HttpClient.newHttpClient();
    private HttpEndpoint endpoint;

    @AfterEach
    void stop() throws Exception {
        if (endpoint != null) {
            endpoint.stop();
        }
        HealthStatusTestSupport.reset();
        ConfigLoader.load("src/test/resources/cfg/");
    }

    @Test
    void apiHealthFollowsServerLifecycle() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        ApiEndpoint api = new ApiEndpoint();
        api.start(new EndpointConfig(Map.of("port", port)));
        endpoint = api;
        URI health = URI.create("http://127.0.0.1:" + port + "/health");

        assertPublic(get(health, null), 503, "STARTING");
        HealthStatusTestSupport.markStarted();
        assertPublic(get(health, null), 200, "UP");
        HealthStatusTestSupport.markStopping();
        assertPublic(get(health, null), 503, "STOPPING");
    }

    @Test
    void serviceHealthSharesStatusAndHidesDetailWithoutCredentials() throws Exception {
        RobinServiceEndpoint service = new RobinServiceEndpoint();
        service.auth = new HttpAuth(new EndpointConfig(Map.of("authType", "basic", "authValue", "fixture:synthetic")), "test");
        service.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        service.createContexts();
        service.server.start();
        endpoint = service;
        URI health = URI.create("http://127.0.0.1:" + service.server.getAddress().getPort() + "/health");
        String credentials = "Basic " + Base64.getEncoder()
                .encodeToString("fixture:synthetic".getBytes(StandardCharsets.UTF_8));

        assertPublic(get(health, null), 503, "STARTING");
        HealthStatusTestSupport.markStarted();
        assertPublic(get(health, null), 200, "UP");

        HttpResponse<String> detailed = get(health, credentials);
        assertEquals(200, detailed.statusCode());
        JsonObject body = JsonParser.parseString(detailed.body()).getAsJsonObject();
        assertEquals("UP", body.get("status").getAsString());
        // Stats depend on the queue backend; when they cannot be gathered the status is still reported.
        assertTrue(body.has("listeners") || body.has("detailError"), detailed.body());
    }

    private HttpResponse<String> get(URI uri, String authorization) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri).GET();
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void assertPublic(HttpResponse<String> response, int code, String status) {
        assertEquals(code, response.statusCode(), response.body());
        JsonObject body = JsonParser.parseString(response.body()).getAsJsonObject();
        assertEquals(Set.of("status", "uptime"), body.keySet());
        assertEquals(status, body.get("status").getAsString());
    }
}
