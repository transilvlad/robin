package com.mimecast.robin.config.client;

import com.mimecast.robin.smtp.session.Session;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RequestConfigTest {

    @TempDir
    Path tempDir;

    @Test
    void inlinePayloadIsMagicReplacedLikeTheUrl() {
        Session session = new Session();
        session.putMagic("queueUid", "abc-123");
        RequestConfig config = new RequestConfig(Map.of(
                "url", "http://localhost/{$queueUid}",
                "content", Map.of("payload", "{\"uid\": \"{$queueUid}\"}", "mimeType", "application/json")), session);

        assertEquals("http://localhost/abc-123", config.getUrl());
        assertEquals("{\"uid\": \"abc-123\"}", config.getContent().getLeft());
        assertEquals("application/json", config.getContent().getRight());
    }

    @Test
    void filePayloadRetainsMagicAndLineEndingsAcrossBufferBoundaries() throws IOException {
        String prefix = "x".repeat(4093);
        Path file = tempDir.resolve("payload.txt");
        Files.writeString(file, prefix + "{$queueUid}\r\nsecond {$queueUid}\nlast",
                StandardCharsets.UTF_8);
        Session session = new Session();
        session.putMagic("queueUid", "abc-123");
        RequestConfig config = new RequestConfig(Map.of("content", Map.of(
                "path", file.toString(), "mimeType", "text/plain")), session);

        assertEquals(prefix + "abc-123\r\nsecond abc-123\nlast", config.getContent().getLeft());
        assertEquals("text/plain", config.getContent().getRight());
    }
}
