package com.mimecast.robin.scanners;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ScannerDeliveryMetadataTest {
    private static final String RECEIVED = "From: sender@example.test\r\nTo: owner@example.test\r\nSubject: Payment\r\n\r\nBody\r\n";
    private static final String STORED = "Authentication-Results: robin.example.test; none\r\nX-Scanner-Result: clean\r\n"
            + RECEIVED;

    @TempDir
    Path directory;

    private static String sha256(String value) {
        return HexFormat.of().formatHex(ScannerDeliveryMetadata.sha256().digest(bytes(value)));
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static Map<String, Object> scan(String state, String... recipients) throws Exception {
        Map<String, Object> scan = new HashMap<>();
        scan.put("scanner", "provider-a");
        scan.put("request_id", UUID.randomUUID().toString());
        scan.put("recipients", List.of(recipients));
        scan.put("state", state);
        scan.put("message_sha256", sha256(RECEIVED));
        return scan;
    }

    private Path store(Path mailbox) throws Exception {
        Path message = mailbox.resolve("new/id.eml");
        Files.createDirectories(message.getParent());
        Files.writeString(message, STORED);
        return message;
    }

    @Test
    void aStoredCopyNamesTheScansOfTheBytesTheScannerReceived() throws Exception {
        Path mailbox = directory.resolve("owner");
        Path message = store(mailbox);
        Map<String, Object> scan = scan("completed", "Owner@Example.test");

        ScannerDeliveryMetadata.write(mailbox, message, sha256(STORED), "owner@example.test", List.of(scan));

        Map<String, Object> metadata = ScannerDeliveryMetadata.read(mailbox, message, bytes(STORED));
        assertEquals(sha256(STORED), metadata.get("message_sha256"), "Bound to the stored copy");
        assertInstanceOf(Long.class, metadata.get("recorded_at"), "Served in whole seconds, as written");
        assertEquals(List.of(Map.of("scanner", "provider-a", "request_id", scan.get("request_id"),
                "message_sha256", sha256(RECEIVED))), metadata.get("scans"), "Each scan names the bytes it received");
    }

    @Test
    void onlyCompletedScansOfThisRecipientAreSaved() throws Exception {
        Path mailbox = directory.resolve("owner");
        Path message = store(mailbox);
        Map<String, Object> malformed = scan("completed", "owner@example.test");
        malformed.put("request_id", "not-a-request");

        ScannerDeliveryMetadata.write(mailbox, message, sha256(STORED), "owner@example.test",
                List.of(scan("completed", "other@example.test"), scan("failed", "owner@example.test"), malformed,
                        Map.of("scanner", "rspamd", "score", 1.0)));

        assertTrue(ScannerDeliveryMetadata.read(mailbox, message, bytes(STORED)).isEmpty());
        assertFalse(Files.exists(mailbox.resolve(ScannerDeliveryMetadata.DIRECTORY)), "Nothing is written");
    }

    @Test
    void referencesFollowTheirMessageBetweenFoldersAndNotItsChanges() throws Exception {
        Path mailbox = directory.resolve("owner");
        Path message = store(mailbox);
        ScannerDeliveryMetadata.write(mailbox, message, sha256(STORED), "owner@example.test",
                List.of(scan("completed", "owner@example.test")));

        Path moved = mailbox.resolve(".Archive/cur/id.eml");
        Files.createDirectories(moved.getParent());
        Files.move(message, moved);

        assertFalse(ScannerDeliveryMetadata.read(mailbox, moved, bytes(STORED)).isEmpty());
        assertTrue(ScannerDeliveryMetadata.read(mailbox, moved, bytes(STORED + "changed")).isEmpty());
    }

    @Test
    void referencesExpireAfterADay() throws Exception {
        Path mailbox = directory.resolve("owner");
        Path message = store(mailbox);
        ScannerDeliveryMetadata.write(mailbox, message, sha256(STORED), "owner@example.test",
                List.of(scan("completed", "owner@example.test")));
        Path file;
        try (Stream<Path> files = Files.walk(mailbox.resolve(ScannerDeliveryMetadata.DIRECTORY))) {
            file = files.filter(Files::isRegularFile).findFirst().orElseThrow();
        }
        long old = Instant.now().getEpochSecond() - ScannerDeliveryMetadata.RETENTION_SECONDS - 1;
        Files.writeString(file, Files.readString(file).replaceFirst("\"recorded_at\":\\d+", "\"recorded_at\":" + old));
        Files.setLastModifiedTime(file, FileTime.from(Instant.ofEpochSecond(old)));

        assertTrue(ScannerDeliveryMetadata.read(mailbox, message, bytes(STORED)).isEmpty(), "Not served once expired");

        // The next write to the same shard removes it; find another message name in that shard.
        String shard = file.getParent().getFileName().toString();
        for (int i = 0; ; i++) {
            Path candidate = mailbox.resolve("new/other-" + i + ".eml");
            String key = HexFormat.of().formatHex(ScannerDeliveryMetadata.sha256().digest(
                    candidate.getFileName().toString().getBytes(StandardCharsets.UTF_8)));
            if (key.startsWith(shard)) {
                Files.writeString(candidate, STORED);
                ScannerDeliveryMetadata.write(mailbox, candidate, sha256(STORED), "owner@example.test",
                        List.of(scan("completed", "owner@example.test")));
                break;
            }
        }
        assertFalse(Files.exists(file), "Removed by the next write to its shard");
    }

    @Test
    void aCorruptReferencesFileIsLoggedAndServesNoReferences() throws Exception {
        Path mailbox = directory.resolve("owner");
        Path message = store(mailbox);
        ScannerDeliveryMetadata.write(mailbox, message, sha256(STORED), "owner@example.test",
                List.of(scan("completed", "owner@example.test")));
        Path file;
        try (Stream<Path> files = Files.walk(mailbox.resolve(ScannerDeliveryMetadata.DIRECTORY))) {
            file = files.filter(Files::isRegularFile).findFirst().orElseThrow();
        }
        Files.writeString(file, "{\"message_sha256\": ");

        Logger logger = (Logger) LogManager.getLogger(ScannerDeliveryMetadata.class);
        List<String> warnings = new CopyOnWriteArrayList<>();
        AbstractAppender appender = new AbstractAppender("scanner-metadata-test", null, null, true,
                Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                if (event.getLevel() == Level.WARN) {
                    warnings.add(event.getMessage().getFormattedMessage());
                }
            }
        };
        Level previousLevel = logger.getLevel();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.WARN);
        try {
            assertTrue(ScannerDeliveryMetadata.read(mailbox, message, bytes(STORED)).isEmpty());
        } finally {
            logger.removeAppender(appender);
            logger.setLevel(previousLevel);
            appender.stop();
        }
        assertEquals(1, warnings.size());
        assertTrue(warnings.getFirst().contains(file.toString()), "Names the file: " + warnings.getFirst());
    }

    @Test
    void theFolderNameIsReservedInAnyCase() {
        assertTrue(ScannerDeliveryMetadata.isReserved(".scanner-metadata"));
        assertTrue(ScannerDeliveryMetadata.isReserved(".Scanner-Metadata"));
        assertFalse(ScannerDeliveryMetadata.isReserved("scanner-metadata"));
    }
}
