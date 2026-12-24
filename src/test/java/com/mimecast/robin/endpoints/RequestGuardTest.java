package com.mimecast.robin.endpoints;

import com.mimecast.robin.config.server.EndpointConfig;
import com.mimecast.robin.main.Foundation;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RequestGuardTest {
    private final HttpClient client = HttpClient.newHttpClient();
    private ApiEndpoint api;
    private String base;
    private int port;

    @BeforeAll
    void start() throws Exception {
        Foundation.init("src/test/resources/cfg/");
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        api = new ApiEndpoint();
        api.start(new EndpointConfig(Map.of("port", port, "authType", "none", "maxRequestBytes", 1024,
                "allowedHosts", List.of("listed.example.com", "listed_host.example.com"),
                "storagePath", Files.createTempDirectory("robin-guard-").toString())));
        base = "http://127.0.0.1:" + port;
        this.port = port;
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
                .POST(HttpRequest.BodyPublishers.ofString("{\"uids\":[\"absent\"]}"))
                .build(), HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());
    }

    @Test
    void aChangeFromAnotherSiteIsRefused() throws Exception {
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create(base + "/client/queue/delete"))
                .header("Content-Type", "application/json")
                .header("Origin", "http://attacker.test")
                .POST(HttpRequest.BodyPublishers.ofString("{\"uids\":[\"absent\"]}"))
                .build(), HttpResponse.BodyHandlers.ofString());

        assertEquals(403, response.statusCode());
    }

    @Test
    void aChangeFromThisServersOwnPageIsServed() throws Exception {
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create(base + "/client/queue/delete"))
                .header("Content-Type", "application/json")
                .header("Origin", base)
                .POST(HttpRequest.BodyPublishers.ofString("{\"uids\":[\"absent\"]}"))
                .build(), HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());
    }

    @Test
    void aPlainTextOrFormBodyIsRefused() throws Exception {
        for (String type : new String[]{"text/plain", "application/x-www-form-urlencoded"}) {
            HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create(base + "/client/queue/delete"))
                    .header("Content-Type", type)
                    .POST(HttpRequest.BodyPublishers.ofString("{\"uids\":[\"absent\"]}"))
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

    @Test
    void anUploadedFileThatEndsInTwoDashesKeepsThem() {
        // A multipart message saved without a final newline ends in its closing boundary.
        String message = "Subject: x\r\nContent-Type: multipart/mixed; boundary=inner\r\n\r\n"
                + "--inner\r\n\r\nbody\r\n--inner--";
        String body = "--b\r\nContent-Disposition: form-data; name=\"file\"; filename=\"m.eml\"\r\n\r\n"
                + message + "\r\n--b--\r\n";

        assertArrayEquals(message.getBytes(StandardCharsets.ISO_8859_1),
                ApiEndpointUtils.extractMultipartFileBytes(body.getBytes(StandardCharsets.ISO_8859_1), "b"));
    }

    @Test
    void aHostHeaderOfOnlyACommaIsARequestWithoutAHost() throws Exception {
        // Later Java versions refuse such a header themselves, before the request is handled.
        int status = status("GET", "/client/queue/list", "Host: ,");
        assertTrue(status == 200 || status == 400, "status " + status);
    }

    @Test
    void aRequestWithoutCredentialsForANameARebindingSiteCouldUseIsRefused() throws Exception {
        assertEquals(403, status("GET", "/client/queue/list", "Host: rebind.attacker.test"));
        assertEquals(200, status("GET", "/client/queue/list", "Host: listed.example.com:" + port));
        assertEquals(200, status("GET", "/client/queue/list", "Host: robin:" + port));
        assertEquals(200, status("GET", "/client/queue/list", "Host: localhost"));
    }

    @Test
    void anOriginAReverseProxyForwardsIsThisServer() throws Exception {
        String delete = "/client/queue/delete";
        assertEquals(200, status("POST", delete, "Host: robin:8090", "Origin: https://mail.example.com:8443",
                "X-Forwarded-Host: mail.example.com", "X-Forwarded-Port: 8443"));
        assertEquals(200, status("POST", delete, "Host: robin:8090", "Origin: https://mail.example.com",
                "Forwarded: for=192.0.2.1;host=mail.example.com;proto=https"));
        assertEquals(200, status("POST", delete, "Host: robin:8090", "Origin: https://listed.example.com"));
        assertEquals(403, status("POST", delete, "Host: robin:8090", "Origin: https://mail.example.com:8443",
                "X-Forwarded-Host: mail.example.com", "X-Forwarded-Port: 443"));
        assertEquals(403, status("POST", delete, "Host: robin:8090", "Origin: https://mail.example.com"));
    }

    @Test
    void anOriginNamedWithAnUnderscoreIsReadAsAnyOther() throws Exception {
        // java.net.URI gives no host for such a name, which a container can have.
        String delete = "/client/queue/delete";
        assertEquals(200, status("POST", delete, "Host: robin_mta:8090", "Origin: http://robin_mta:8090"));
        assertEquals(200, status("POST", delete, "Host: robin_mta", "Origin: http://ROBIN_MTA"));
        assertEquals(200, status("POST", delete, "Host: robin:8090", "Origin: https://listed_host.example.com"));
        assertEquals(403, status("POST", delete, "Host: robin_mta:8090", "Origin: http://robin_mta:8091"));
        assertEquals(403, status("POST", delete, "Host: robin_mta:8090", "Origin: http://other_host:8090"));
        assertEquals(403, status("POST", delete, "Host: robin_mta:8090", "Origin: http://robin_mta:8090@attacker.test"));
        assertEquals(403, status("POST", delete, "Host: robin_mta:8090", "Origin: http://attacker.test@robin_mta:8090"));
        assertEquals(403, status("POST", delete, "Host: robin_mta:8090", "Origin: http://robin_mta:port"));
        assertEquals(403, status("POST", delete, "Host: robin_mta:8090", "Origin: null"));
    }

    @Test
    void aChunkedBodyOverTheLimitIsRefusedWith413ByTheStore() throws Exception {
        byte[] body = ("{\"subject\":\"" + "a".repeat(4096) + "\"}").getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create(base + "/store/example.com/tony/drafts"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(body)))
                .build(), HttpResponse.BodyHandlers.ofString());

        assertEquals(413, response.statusCode());
    }

    @Test
    void aBodyOverTheLimitIsReadBeforeTheRefusalSoTheClientGetsIt() throws Exception {
        String json = "{\"uids\":[\"" + "a".repeat(1500) + "\"]}";
        assertEquals(413, refusedAfterTheWholeBody("Content-Length: " + json.length(),
                json.substring(0, 1200), json.substring(1200)));
        assertEquals(413, refusedAfterTheWholeBody("Transfer-Encoding: chunked",
                chunk(json.substring(0, 1200)), chunk(json.substring(1200)) + "0\r\n\r\n"));
    }

    private static String chunk(String data) {
        return Integer.toHexString(data.length()) + "\r\n" + data + "\r\n";
    }

    /**
     * Sends the first part of a body over the limit, checks no answer comes before the rest, and reads the answer.
     */
    private int refusedAfterTheWholeBody(String framing, String first, String rest) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            OutputStream out = socket.getOutputStream();
            out.write(("POST /client/queue/delete HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\n"
                    + framing + "\r\n\r\n" + first).getBytes(StandardCharsets.US_ASCII));
            out.flush();
            socket.setSoTimeout(500);
            InputStream in = socket.getInputStream();
            assertThrows(SocketTimeoutException.class, in::read, "answered before the body was read");

            out.write(rest.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            socket.setSoTimeout(10_000);
            String statusLine = new BufferedReader(new InputStreamReader(in, StandardCharsets.US_ASCII)).readLine();
            return Integer.parseInt(statusLine.split(" ")[1]);
        }
    }

    /**
     * Sends a request with chosen headers, which HttpClient does not allow for Host.
     */
    private int status(String method, String path, String... headers) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(10_000);
            StringBuilder request = new StringBuilder(method + " " + path + " HTTP/1.1\r\n");
            for (String header : headers) {
                request.append(header).append("\r\n");
            }
            String body = "POST".equals(method) ? "{\"uids\":[\"absent\"]}" : "";
            if (!body.isEmpty()) {
                request.append("Content-Type: application/json\r\nContent-Length: ").append(body.length()).append("\r\n");
            }
            request.append("Connection: close\r\n\r\n").append(body);
            socket.getOutputStream().write(request.toString().getBytes(StandardCharsets.US_ASCII));
            String statusLine = new BufferedReader(new InputStreamReader(socket.getInputStream(),
                    StandardCharsets.US_ASCII)).readLine();
            return Integer.parseInt(statusLine.split(" ")[1]);
        }
    }
}
