package com.mimecast.robin.endpoints;

import com.mimecast.robin.config.server.EndpointConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HeapDumpEndpointTest {
    private final HttpClient client = HttpClient.newHttpClient();
    private final List<String> dumps = new CopyOnWriteArrayList<>();
    private ServiceEndpoint endpoint;
    private URI heapDump;

    @BeforeEach
    void start() throws Exception {
        endpoint = new ServiceEndpoint();
        endpoint.auth = new HttpAuth(new EndpointConfig(Map.of("authType", "none")), "test");
        endpoint.heapDumper = dumps::add;
        endpoint.server = HttpEndpoint.createServer(0);
        endpoint.server.createContext("/heapdump", endpoint::handleHeapDump);
        endpoint.server.start();
        heapDump = URI.create("http://127.0.0.1:" + endpoint.server.getAddress().getPort() + "/heapdump");
    }

    @AfterEach
    void stop() {
        endpoint.stop();
    }

    @Test
    void aGetDoesNotDump() throws Exception {
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(heapDump).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(405, response.statusCode());
        assertTrue(dumps.isEmpty());
    }

    @Test
    void anotherDumpIsRefusedForAWhile() throws Exception {
        assertEquals(200, post().statusCode());
        HttpResponse<String> again = post();

        assertEquals(429, again.statusCode());
        assertTrue(again.headers().firstValue("Retry-After").isPresent());
        assertEquals(1, dumps.size());
    }

    @Test
    void onlyOneDumpRunsAtATime() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        endpoint.heapDumper = path -> {
            started.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        CompletableFuture<HttpResponse<String>> first = client.sendAsync(
                HttpRequest.newBuilder(heapDump).POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
        assertTrue(started.await(10, TimeUnit.SECONDS));

        HttpResponse<String> second = post();
        release.countDown();

        assertEquals(429, second.statusCode());
        assertTrue(second.body().contains("already running"), second.body());
        assertEquals(200, first.get(10, TimeUnit.SECONDS).statusCode());
    }

    @Test
    void aFailedDumpDoesNotDelayTheNext() throws Exception {
        endpoint.heapDumper = path -> {
            throw new IOException("No space left on device");
        };
        assertEquals(500, post().statusCode());

        endpoint.heapDumper = dumps::add;
        assertEquals(200, post().statusCode());
        assertEquals(1, dumps.size());
    }

    @Test
    void credentialsAreAskedForBeforeTheMethodIsChecked() throws Exception {
        endpoint.auth = new HttpAuth(new EndpointConfig(Map.of("authType", "basic", "authValue", "admin:secret")), "test");

        HttpResponse<String> response = client.send(HttpRequest.newBuilder(heapDump).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(401, response.statusCode());
    }

    private HttpResponse<String> post() throws Exception {
        return client.send(HttpRequest.newBuilder(heapDump).POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
