package com.mimecast.robin.endpoints;

import com.google.gson.Gson;
import com.mimecast.robin.config.server.EndpointConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Foundation;
import com.mimecast.robin.queue.PersistentQueue;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;

import javax.naming.ConfigurationException;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for raw EML upload mode on client endpoints.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Execution(ExecutionMode.SAME_THREAD)
@Isolated
class ApiEndpointRawUploadTest {

    private HttpClient httpClient;
    private Gson gson;
    private ApiEndpoint apiEndpoint;
    private String baseUrl;
    private String previousStoragePath;

    @TempDir
    static Path tempDir;

    @BeforeAll
    void setUp() throws IOException, ConfigurationException {
        Foundation.init("src/test/resources/cfg/");
        previousStoragePath = Config.getServer().getStorage().getStringProperty("path");
        Config.getServer().getStorage().getMap().put("path", tempDir.resolve("store").toString());

        apiEndpoint = new ApiEndpoint();
        int testPort = findFreePort();
        baseUrl = "http://localhost:" + testPort;

        Map<String, Object> configMap = new HashMap<>();
        configMap.put("port", testPort);
        configMap.put("authType", "none");

        apiEndpoint.start(new EndpointConfig(configMap));

        try {
            Thread.sleep(200);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        httpClient = HttpClient.newHttpClient();
        gson = new Gson();
    }

    @AfterAll
    void tearDown() {
        if (apiEndpoint != null) {
            apiEndpoint.stop();
        }
        try {
            PersistentQueue.getInstance().clear();
        } catch (Exception ignored) {
        }
        if (previousStoragePath != null) {
            Config.getServer().getStorage().getMap().put("path", previousStoragePath);
        }
    }

    @Test
    void aJsonCaseNamingALocalFileIsRefused() throws Exception {
        String body = "{\"envelopes\":[{\"mail\":\"tony@example.com\",\"rcpt\":[\"pepper@example.com\"],"
                + "\"file\":\"src/test/resources/cfg/users.json5\"}]}";
        for (String path : new String[]{"/client/queue", "/client/send"}) {
            HttpResponse<String> response = httpClient.send(HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + path))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build(), HttpResponse.BodyHandlers.ofString());

            assertEquals(400, response.statusCode(), path);
            assertTrue(response.body().contains("may not name local files"), response.body());
        }
    }

    @Test
    void uploadsStoredAtTheSameMomentUnderOneNameEachKeepTheirOwnMessage() throws Exception {
        int uploads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(uploads);
        try {
            for (int round = 0; round < 20; round++) {
                String name = "same-" + round + ".eml";
                CountDownLatch start = new CountDownLatch(1);
                List<Future<String>> stored = new ArrayList<>();
                for (int i = 0; i < uploads; i++) {
                    byte[] message = ("Subject: Upload " + i + "\r\n\r\n").getBytes(StandardCharsets.UTF_8);
                    stored.add(pool.submit(() -> {
                        start.await();
                        return ApiEndpointUtils.persistUploadedEml("tony@example.com", message, name);
                    }));
                }
                start.countDown();

                Set<String> paths = new HashSet<>();
                for (int i = 0; i < uploads; i++) {
                    String path = stored.get(i).get(30, TimeUnit.SECONDS);
                    assertTrue(paths.add(path), "Two uploads were stored in " + path);
                    assertEquals("Subject: Upload " + i + "\r\n\r\n", Files.readString(Path.of(path)));
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void testQueueRawUploadMessageRfc822() throws Exception {
        String eml = "From: tony@example.com\r\n" +
                "To: pepper@example.com\r\n" +
                "Subject: Raw upload test\r\n" +
                "\r\n" +
                "Hello from raw upload.\r\n";

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/client/queue?mail=tony@example.com&rcpt=pepper@example.com"))
                .header("Content-Type", "message/rfc822")
                .POST(HttpRequest.BodyPublishers.ofString(eml, StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(202, response.statusCode());
        assertTrue(response.headers().firstValue("Content-Type").orElse("").contains("application/json"));

        @SuppressWarnings("unchecked")
        Map<String, Object> map = gson.fromJson(response.body(), Map.class);
        assertEquals("QUEUED", map.get("status"));
        assertNotNull(map.get("uploadedFile"));
        // The queue item UID, used by /client/queue/delete, retry and bounce.
        assertTrue(map.get("uid") instanceof String uid && !uid.isBlank(), "Response should carry the queue UID");

        // Verify the uploaded file path is non-empty and ends with .eml.
        String uploadedFile = (String) map.get("uploadedFile");
        assertNotNull(uploadedFile);
        assertTrue(uploadedFile.endsWith(".eml"), "Uploaded file should have .eml extension");
    }

    @Test
    void testQueueJsonCaseWithSubjectAndMessageIsBuiltAndStored() throws Exception {
        String body = "{\"mx\": [\"127.0.0.1\"], \"envelopes\": [{\"mail\": \"tony@example.com\","
                + " \"rcpt\": [\"pepper@example.com\"], \"subject\": \"Queued text\", \"message\": \"Queued body.\"}]}";

        HttpResponse<String> response = httpClient.send(HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/client/queue"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build(), HttpResponse.BodyHandlers.ofString());

        assertEquals(202, response.statusCode(), response.body());
        @SuppressWarnings("unchecked")
        Map<String, Object> map = gson.fromJson(response.body(), Map.class);
        var item = PersistentQueue.getInstance().getByUID((String) map.get("uid"));
        assertNotNull(item);
        String stored = new String(item.getPayload().getSession().getEnvelopes().getFirst().readMessageBytes(),
                StandardCharsets.UTF_8);
        assertTrue(stored.contains("Subject: Queued text"), stored);
        assertTrue(stored.endsWith("\r\nQueued body."), stored);
    }

    @Test
    void testQueueJsonCaseWithoutAMessageIsRefused() throws Exception {
        String body = "{\"envelopes\": [{\"mail\": \"tony@example.com\", \"rcpt\": [\"pepper@example.com\"]}]}";

        HttpResponse<String> response = httpClient.send(HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/client/queue"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build(), HttpResponse.BodyHandlers.ofString());

        assertEquals(400, response.statusCode(), response.body());
        assertTrue(response.body().contains("no message to queue"), response.body());
    }

    private static int findFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
