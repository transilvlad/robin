package com.mimecast.robin.endpoints;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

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
}
