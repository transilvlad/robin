package com.mimecast.robin.storage.s3;

import com.mimecast.robin.config.S3Config;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class S3ClientTest {
    private static final String MESSAGE = "From: sender@example.com\r\nSubject: Test\r\n\r\nBody\r\n";

    @TempDir
    Path tempDir;

    private static S3Config config(MockWebServer server, Map<String, Object> extra) {
        Map<String, Object> map = new HashMap<>();
        map.put("endpoint", server.url("/").toString());
        map.put("bucket", "mail");
        map.put("accessKey", "robin");
        map.put("secretKey", "secret");
        map.putAll(extra);
        return new S3Config(map);
    }

    @Test
    void aFileIsPutSignedWithItsHashAndMetadata() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(200));
            server.start();
            Path file = Files.writeString(tempDir.resolve("message.eml"), MESSAGE);
            Map<String, String> metadata = new LinkedHashMap<>();
            metadata.put("mail-from", "sender@example.com");

            new S3Client().put(config(server, Map.of("region", "eu-central-1")), "in/2026/12/31/uid 1.eml", file, metadata);

            RecordedRequest request = server.takeRequest(2, TimeUnit.SECONDS);
            assertNotNull(request);
            assertEquals("PUT", request.getMethod());
            assertEquals("/mail/in/2026/12/31/uid%201.eml", request.getPath());
            assertEquals(MESSAGE, request.getBody().readUtf8());
            assertEquals("message/rfc822", request.getHeader("Content-Type"));
            assertEquals(S3Signer.sha256(MESSAGE.getBytes(StandardCharsets.UTF_8)), request.getHeader("x-amz-content-sha256"));
            assertEquals("sender@example.com", request.getHeader("x-amz-meta-mail-from"));
            assertTrue(request.getHeader("x-amz-date").matches("\\d{8}T\\d{6}Z"));

            // The signature is the one the store computes from the request as it arrived.
            Map<String, String> signed = new LinkedHashMap<>();
            signed.put("host", request.getHeader("Host"));
            signed.put("x-amz-content-sha256", request.getHeader("x-amz-content-sha256"));
            signed.put("x-amz-date", request.getHeader("x-amz-date"));
            signed.put("x-amz-meta-mail-from", request.getHeader("x-amz-meta-mail-from"));
            assertEquals(S3Signer.authorization("PUT", request.getPath(), signed, request.getHeader("x-amz-content-sha256"),
                    "eu-central-1", "robin", "secret"), request.getHeader("Authorization"));
            assertTrue(request.getHeader("Authorization").contains("Credential=robin/"));
            assertTrue(request.getHeader("Authorization").contains("/eu-central-1/s3/aws4_request"));
        }
    }

    @Test
    void bytesArePutTheSameWay() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(200));
            server.start();

            new S3Client().put(config(server, Map.of()), "key.eml", MESSAGE.getBytes(StandardCharsets.UTF_8), Map.of());

            RecordedRequest request = server.takeRequest(2, TimeUnit.SECONDS);
            assertNotNull(request);
            assertEquals("/mail/key.eml", request.getPath());
            assertEquals(MESSAGE, request.getBody().readUtf8());
        }
    }

    @Test
    void anErrorAnswerFailsWithItsStatusAndCode() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(404)
                    .setBody("<?xml version=\"1.0\"?><Error><Code>NoSuchBucket</Code><Message>gone</Message></Error>"));
            server.enqueue(new MockResponse().setResponseCode(503));
            server.start();
            S3Config config = config(server, Map.of());

            IOException missing = assertThrows(IOException.class,
                    () -> new S3Client().put(config, "key.eml", new byte[0], Map.of()));
            assertEquals("HTTP 404 NoSuchBucket", missing.getMessage());
            IOException down = assertThrows(IOException.class,
                    () -> new S3Client().put(config, "key.eml", new byte[0], Map.of()));
            assertEquals("HTTP 503", down.getMessage());
        }
    }

    @Test
    void aRedirectIsAFailureAndIsNotFollowed() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", server.url("/login")));
            server.enqueue(new MockResponse().setResponseCode(200).setBody("<html>Sign in</html>"));
            server.start();

            IOException redirected = assertThrows(IOException.class,
                    () -> new S3Client().put(config(server, Map.of()), "key.eml", new byte[0], Map.of()));

            assertEquals("HTTP 302", redirected.getMessage());
            assertEquals(1, server.getRequestCount());
        }
    }

    @Test
    void aKeyWithDotSegmentsIsSignedAsItIsSent() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(200));
            server.start();

            new S3Client().put(config(server, Map.of("accessKey", " robin\n")), "a/../b/./key.eml", new byte[0], Map.of());

            RecordedRequest request = server.takeRequest(2, TimeUnit.SECONDS);
            assertNotNull(request);
            assertEquals("/mail/b/key.eml", request.getPath());
            Map<String, String> signed = new LinkedHashMap<>();
            signed.put("host", request.getHeader("Host"));
            signed.put("x-amz-content-sha256", request.getHeader("x-amz-content-sha256"));
            signed.put("x-amz-date", request.getHeader("x-amz-date"));
            assertEquals(S3Signer.authorization("PUT", request.getPath(), signed, request.getHeader("x-amz-content-sha256"),
                    "us-east-1", "robin", "secret"), request.getHeader("Authorization"));
        }
    }

    @Test
    void theBucketIsInTheHostNameForAmazonAndInThePathForAnEndpointOfYourOwn() throws Exception {
        S3Config amazon = new S3Config(new HashMap<>(Map.of("bucket", "mail-copies", "region", "eu-west-1")));
        assertEquals("https://mail-copies.s3.eu-west-1.amazonaws.com/robin/2026/a%20b.eml",
                S3Client.target(amazon, "robin/2026/a b.eml").toString());

        S3Config own = new S3Config(new HashMap<>(Map.of("bucket", "mail-copies", "endpoint", "http://garage:3900")));
        assertEquals("http://garage:3900/mail-copies/robin/2026/a%20b.eml",
                S3Client.target(own, "robin/2026/a b.eml").toString());

        S3Config hostStyle = new S3Config(new HashMap<>(Map.of("bucket", "mail-copies",
                "endpoint", "https://objects.example.net", "pathStyle", false)));
        assertEquals("https://mail-copies.objects.example.net/key.eml", S3Client.target(hostStyle, "key.eml").toString());

        assertThrows(IOException.class, () -> S3Client.target(new S3Config(new HashMap<>(Map.of("bucket", "mail",
                "endpoint", "not a url"))), "key.eml"));
    }

    @Test
    void aStoreThatCannotBeReachedFailsNamingWhy() {
        S3Config config = new S3Config(new HashMap<>(Map.of("endpoint", "http://object-store.invalid:3900",
                "bucket", "mail", "accessKey", "robin", "secretKey", "secret")));

        IOException unreachable = assertThrows(IOException.class,
                () -> new S3Client().put(config, "key.eml", new byte[0], Map.of()));

        assertTrue(unreachable.getMessage().startsWith("store not reached (UnknownHostException: "), unreachable.getMessage());
    }

    @Test
    void aStoreWithNoBucketSetIsNotCalled() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();

            assertThrows(IOException.class,
                    () -> new S3Client().put(config(server, Map.of("bucket", " ")), "key.eml", new byte[0], Map.of()));
            assertEquals(0, server.getRequestCount());
        }
    }

    @Test
    void settingsHaveTheDocumentedDefaults() {
        S3Config config = new S3Config(new HashMap<>());

        assertFalse(config.isEnabled());
        assertFalse(config.isSync());
        assertEquals("https://s3.us-east-1.amazonaws.com", config.getEndpoint());
        assertFalse(config.isPathStyle());
        assertEquals("", config.getKeyPrefix());
        assertEquals(2, config.getInlineSaveMaxAttempts());
        assertEquals(3, config.getInlineSaveRetryDelay());
        assertEquals("retry", config.getFailureBehaviour());
        assertEquals(30, config.getMaxRetryCount());
        assertFalse(config.isBounce());

        S3Config own = new S3Config(new HashMap<>(Map.of("endpoint", "http://garage:3900/", "keyPrefix", "/mail",
                "mode", "SYNC", "region", "garage")));
        assertTrue(own.isSync());
        assertEquals("http://garage:3900", own.getEndpoint());
        assertTrue(own.isPathStyle());
        assertEquals("mail/", own.getKeyPrefix());
    }
}
