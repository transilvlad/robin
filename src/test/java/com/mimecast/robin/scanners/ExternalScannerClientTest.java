package com.mimecast.robin.scanners;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.mimecast.robin.config.server.ScannerConfig.Stage;
import com.mimecast.robin.smtp.InMemoryMessageSource;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import okio.Buffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

class ExternalScannerClientTest {
    @TempDir
    static Path dir;
    private static SSLContext tls;
    private static OkHttpClient trustedClient;
    private MockWebServer server;
    private Function<RecordedRequest, MockResponse> responder;
    private final String requestId = UUID.randomUUID().toString();
    private ScanRequest request;

    @BeforeAll
    static void certificates() throws Exception {
        String executable = System.getProperty("os.name").startsWith("Windows") ? "keytool.exe" : "keytool";
        Path keytool = Path.of(System.getProperty("java.home"), "bin", executable);
        Path storePath = dir.resolve("scanner.p12");
        Path output = dir.resolve("keytool.log");
        Process process = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", "scanner",
                "-keyalg", "RSA", "-dname", "CN=localhost", "-ext", "SAN=dns:localhost", "-validity", "2",
                "-storetype", "PKCS12", "-keystore", storePath.toString(), "-storepass", "test-only-password")
                .redirectErrorStream(true).redirectOutput(output.toFile()).start();
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            fail("Certificate generation timed out");
        }
        assertEquals(0, process.exitValue(), Files.readString(output));
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(storePath)) {
            store.load(input, "test-only-password".toCharArray());
        }
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, "test-only-password".toCharArray());
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(store);
        tls = SSLContext.getInstance("TLS");
        tls.init(keys.getKeyManagers(), trust.getTrustManagers(), null);
        trustedClient = new OkHttpClient.Builder().sslSocketFactory(tls.getSocketFactory(),
                (X509TrustManager) trust.getTrustManagers()[0]).build();
    }

    @BeforeEach
    void start() throws Exception {
        server = new MockWebServer();
        server.useHttps(tls.getSocketFactory(), false);
        responder = ignored -> response(completed());
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                return responder.apply(request);
            }
        });
        server.start();
        request = new ScanRequest("opaque", new InMemoryMessageSource(new byte[]{0}),
                new Gson().toJsonTree(Map.of("request_id", requestId, "mode", "inline")).getAsJsonObject());
    }

    @AfterEach
    void stop() throws Exception {
        server.shutdown();
    }

    @Test
    void postsAuthenticatedRequest() throws Exception {
        assertEquals("completed", scan().get("state").getAsString());
        RecordedRequest received = server.takeRequest(2, TimeUnit.SECONDS);
        assertNotNull(received);
        assertEquals("POST", received.getMethod());
        assertEquals("/prefix/v1/scan", received.getPath());
        assertEquals("Bearer synthetic-token", received.getHeader("Authorization"));
        assertEquals("application/json", received.getHeader("Accept"));
        JsonObject expected = new Gson().toJsonTree(Map.of("request_id", requestId, "mode", "inline",
                "message", Map.of("id", "opaque", "mime_base64", "AA=="))).getAsJsonObject();
        assertEquals(String.valueOf(request.getContentLength()), received.getHeader("Content-Length"));
        assertEquals(expected, ScannerProtocol.parse(received.getBody().readUtf8()));
    }

    @ParameterizedTest
    @ValueSource(ints = {202, 301, 302, 307, 401, 409, 413, 429, 500, 503})
    void nonSuccessStatusFails(int status) throws Exception {
        responder = ignored -> response(completed()).setResponseCode(status)
                .setHeader("Location", server.url("/credential-leak").toString());
        assertThrows(IOException.class, this::scan);
        assertEquals(1, server.getRequestCount());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"state\":\"completed\",\"state\":\"failed\"}", "null",
            "{\"request_id\":\"invalid\"}", "{not-json}", "{} {}", "/* comment */ {}", "{\"a\":NaN}"})
    void malformedBodiesFail(String body) {
        // The client only parses; the processor applies protocol validation to every transport.
        responder = ignored -> response(body);
        assertThrows(IOException.class, this::scanAndValidate);
    }

    @Test
    void invalidResponsesFailValidation() throws Exception {
        for (String defect : List.of("identity", "expiry", "pending", "unknown", "confidence", "header")) {
            JsonObject body = ScannerProtocol.parse(completed());
            switch (defect) {
                case "identity" -> body.addProperty("request_id", UUID.randomUUID().toString());
                case "expiry" -> body.addProperty("expires_at", Instant.now().getEpochSecond() - 1);
                case "pending" -> {
                    body.addProperty("state", "queued");
                    body.remove("result");
                }
                case "unknown" -> body.addProperty("status_url", "https://elsewhere.example");
                case "confidence" -> body.getAsJsonObject("result").addProperty("confidence", 1.01);
                case "header" -> body.getAsJsonObject("result").add("headers", new Gson().toJsonTree(List.of(
                        Map.of("name", "X-Scanner-Result", "value", "yes\r\nInjected: yes"))));
            }
            responder = ignored -> response(body.toString());
            assertThrows(IOException.class, this::scanAndValidate, defect);
        }
    }

    @Test
    void boundsResponseTypeSizeAndTime() throws Exception {
        responder = ignored -> response(completed()).setHeader("Content-Type", "text/plain");
        assertThrows(IOException.class, this::scan);
        responder = ignored -> response(completed()).setHeader("Content-Type", "application/json; charset=iso-8859-1");
        assertThrows(IOException.class, this::scan);
        responder = ignored -> response(completed()).setBody(new Buffer().write(new byte[]{(byte) 0xff}));
        assertThrows(IOException.class, this::scan);
        responder = ignored -> response(completed() + " ".repeat(2048));
        assertThrows(IOException.class, this::scan);
        responder = ignored -> new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE);
        Stage stage = stage("localhost");
        assertThrows(IOException.class, () -> ExternalScannerClient.scan(trustedClient,
                new Stage(stage.id(), stage.url(), stage.token(), 1, stage.maxMessageBytes(), stage.maxResponseBytes()),
                request));
    }

    @Test
    void verifiesCertificates() {
        assertThrows(IOException.class, () -> ExternalScannerClient.scan(stage("localhost"), request));
        assertThrows(IOException.class, () -> ExternalScannerClient.scan(trustedClient, stage("127.0.0.1"), request));
        assertThrows(IOException.class, () -> ExternalScannerClient.scan(trustedClient,
                new Stage("first", URI.create("http://localhost:" + server.getPort()), "synthetic", 1, 1024, 1024), request));
    }

    private Stage stage(String host) {
        return new Stage("first", URI.create("https://" + host + ":" + server.getPort() + "/prefix/"),
                "synthetic-token", 10, 1024, 1024);
    }

    private JsonObject scan() throws IOException {
        return ExternalScannerClient.scan(trustedClient, stage("localhost"), request);
    }

    private void scanAndValidate() throws IOException {
        ScannerProtocol.validateResponse(scan(), requestId);
    }

    private MockResponse response(String body) {
        return new MockResponse().setHeader("Content-Type", "application/json; charset=utf-8").setBody(body);
    }

    private String completed() {
        return new Gson().toJson(Map.of("request_id", requestId, "state", "completed",
                "expires_at", Instant.now().getEpochSecond() + 7200,
                "result", Map.of("verdict", "no_finding", "recommendation", "none")));
    }
}
