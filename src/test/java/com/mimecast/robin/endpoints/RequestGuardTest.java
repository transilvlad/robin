package com.mimecast.robin.endpoints;

import com.mimecast.robin.config.server.EndpointConfig;
import com.mimecast.robin.main.Foundation;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.io.ByteArrayInputStream;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RequestGuardTest {
    private final HttpClient client = HttpClient.newHttpClient();
    private ApiEndpoint api;
    private String base;

    @BeforeAll
    void start() throws Exception {
        Foundation.init("src/test/resources/cfg/");
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        api = new ApiEndpoint();
        api.start(new EndpointConfig(Map.of("port", port, "authType", "none", "maxRequestBytes", 1024)));
        base = "http://127.0.0.1:" + port;
    }

    @AfterAll
    void stop() {
        api.stop();
    }

    @Test
    void aBodyDeclaredOverTheLimitIsRefusedBeforeItIsRead() throws Exception {
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create(base + "/client/queue/delete"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"uids\":[\"" + "a".repeat(4096) + "\"]}"))
                .build(), HttpResponse.BodyHandlers.ofString());

        assertEquals(413, response.statusCode());
    }

    @Test
    void aChunkedBodyThatGrowsOverTheLimitIsRefused() throws Exception {
        byte[] body = ("{\"uids\":[\"" + "a".repeat(4096) + "\"]}").getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create(base + "/client/queue/delete"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(body)))
                .build(), HttpResponse.BodyHandlers.ofString());

        assertEquals(413, response.statusCode());
    }

    @Test
    void aBodyWithinTheLimitIsServed() throws Exception {
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create(base + "/client/queue/delete"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"uids\":[]}"))
                .build(), HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());
    }

    @Test
    void aChangeFromAnotherSiteIsRefused() throws Exception {
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create(base + "/client/queue/delete"))
                .header("Content-Type", "application/json")
                .header("Origin", "http://attacker.test")
                .POST(HttpRequest.BodyPublishers.ofString("{\"uids\":[]}"))
                .build(), HttpResponse.BodyHandlers.ofString());

        assertEquals(403, response.statusCode());
    }

    @Test
    void aChangeFromThisServersOwnPageIsServed() throws Exception {
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create(base + "/client/queue/delete"))
                .header("Content-Type", "application/json")
                .header("Origin", base)
                .POST(HttpRequest.BodyPublishers.ofString("{\"uids\":[]}"))
                .build(), HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());
    }

    @Test
    void aPlainTextOrFormBodyIsRefused() throws Exception {
        for (String type : new String[]{"text/plain", "application/x-www-form-urlencoded"}) {
            HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create(base + "/client/queue/delete"))
                    .header("Content-Type", type)
                    .POST(HttpRequest.BodyPublishers.ofString("{\"uids\":[]}"))
                    .build(), HttpResponse.BodyHandlers.ofString());

            assertEquals(415, response.statusCode(), type);
        }
    }

    @Test
    void theUploadedFileIsTakenFromAMultipartBody() {
        String body = "--b\r\nContent-Disposition: form-data; name=\"note\"\r\n\r\nskip\r\n"
                + "--b\r\nContent-Disposition: form-data; name=\"file\"; filename=\"m.eml\"\r\n\r\n"
                + "Subject: x\r\n\r\nbody\r\n--b--\r\n";

        assertArrayEquals("Subject: x\r\n\r\nbody".getBytes(StandardCharsets.ISO_8859_1),
                ApiEndpointUtils.extractMultipartFileBytes(body.getBytes(StandardCharsets.ISO_8859_1), "b"));
    }
}
