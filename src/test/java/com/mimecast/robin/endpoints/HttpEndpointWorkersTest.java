package com.mimecast.robin.endpoints;

import com.mimecast.robin.config.server.EndpointConfig;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class HttpEndpointWorkersTest {

    @Test
    void aClientThatStallsMidRequestDoesNotHoldUpOthers() throws Exception {
        HttpServer server = HttpEndpoint.createServer(0, 2, 4);
        server.createContext("/health", exchange -> {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        int port = server.getAddress().getPort();
        try (Socket stalled = new Socket("127.0.0.1", port)) {
            OutputStream out = stalled.getOutputStream();
            out.write("GET /hea".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            Thread.sleep(200);

            HttpResponse<Void> response = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/health"))
                            .timeout(Duration.ofSeconds(5)).build(),
                    HttpResponse.BodyHandlers.discarding());

            assertEquals(204, response.statusCode());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void requestAndResponseTimeLimitsAreSet() throws Exception {
        HttpEndpoint.createServer(0).stop(0);
        assertNotNull(System.getProperty("sun.net.httpserver.maxReqTime"));
        assertNotNull(System.getProperty("sun.net.httpserver.maxRspTime"));
    }

    @Test
    void priorityRequestsAreServedWhileTheWorkPoolIsFull() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        HttpEndpoint endpoint = new HttpEndpoint() {
            @Override
            public void start(EndpointConfig config) throws IOException {
                configure(config, "Test");
                server = createServer(0, config.getThreads(), config.getQueue());
                createContext("/slow", exchange -> {
                    try {
                        release.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    exchange.sendResponseHeaders(204, -1);
                    exchange.close();
                });
                createPriorityContext("/health", exchange -> {
                    exchange.sendResponseHeaders(204, -1);
                    exchange.close();
                });
                server.start();
            }
        };
        endpoint.start(new EndpointConfig(Map.of("threads", 1, "queue", 1, "authType", "none")));
        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        String base = "http://127.0.0.1:" + endpoint.server.getAddress().getPort();
        try {
            List<CompletableFuture<HttpResponse<Void>>> slow = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                slow.add(client.sendAsync(HttpRequest.newBuilder(URI.create(base + "/slow")).build(),
                        HttpResponse.BodyHandlers.discarding()));
                Thread.sleep(200);
            }

            HttpResponse<Void> refused = client.send(HttpRequest.newBuilder(URI.create(base + "/slow"))
                    .timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.discarding());
            HttpResponse<Void> health = client.send(HttpRequest.newBuilder(URI.create(base + "/health"))
                    .timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.discarding());

            assertEquals(503, refused.statusCode());
            assertEquals("1", refused.headers().firstValue("Retry-After").orElse(null));
            assertEquals(204, health.statusCode());
            release.countDown();
            for (CompletableFuture<HttpResponse<Void>> future : slow) {
                assertEquals(204, future.get(10, TimeUnit.SECONDS).statusCode());
            }
        } finally {
            release.countDown();
            endpoint.stop();
        }
    }

    @Test
    void theRequestTimeFitsTheLargestBodyAtTheSlowestUpload() {
        assertEquals(60, HttpEndpoint.requestSeconds(0));
        assertEquals(260, HttpEndpoint.requestSeconds(EndpointConfig.DEFAULT_MAX_REQUEST_BYTES));
    }
}
