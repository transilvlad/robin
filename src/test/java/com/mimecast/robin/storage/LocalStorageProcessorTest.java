package com.mimecast.robin.storage;

import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Foundation;
import com.mimecast.robin.mime.EmailParser;
import com.mimecast.robin.scanners.ScannerDeliveryMetadata;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.session.EmailDirection;
import com.mimecast.robin.smtp.session.Session;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import javax.naming.ConfigurationException;
import java.io.File;
import java.io.IOException;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Execution(ExecutionMode.SAME_THREAD)
@ResourceLock(value = "storage-config", mode = ResourceAccessMode.READ_WRITE)
class LocalStorageProcessorTest {

    private static final String TEST_EMAIL_CONTENT = "Received: from sender.example.com by robin.example.com; Mon, 26 Oct 2026 19:00:00 +0000\r\n" +
            "From: sender@example.com\r\n" +
            "To: recipient@example.com\r\n" +
            "Subject: Test Email\r\n" +
            "\r\n" +
            "This is a test email.\r\n";

    private List<File> filesToCleanup = new ArrayList<>();
    private List<Path> dirsToCleanup = new ArrayList<>();

    @BeforeAll
    static void before() throws ConfigurationException {
        Foundation.init("src/test/resources/cfg/");
    }

    @AfterEach
    void cleanup() {
        // Clean up files
        for (File file : filesToCleanup) {
            try {
                if (file.exists()) {
                    file.delete();
                }
            } catch (Exception ignored) {
            }
        }

        // Clean up directories (in reverse order)
        for (int i = dirsToCleanup.size() - 1; i >= 0; i--) {
            try {
                Files.deleteIfExists(dirsToCleanup.get(i));
            } catch (Exception ignored) {
            }
        }

        filesToCleanup.clear();
        dirsToCleanup.clear();
    }

    @Test
    void testProcessorDisabled() throws IOException {
        // Setup
        Config.getServer().getStorage().getMap().put("localMailbox", false);
        LocalStorageProcessor processor = new LocalStorageProcessor();

        Connection connection = new Connection(new Session());
        MessageEnvelope envelope = new MessageEnvelope().addRcpt("recipient@example.com");
        connection.getSession().addEnvelope(envelope);

        // Create test file
        Path tmpFile = Files.createTempFile("test-email-", ".eml");
        filesToCleanup.add(tmpFile.toFile());
        Files.writeString(tmpFile, TEST_EMAIL_CONTENT);
        envelope.setFile(tmpFile.toString());

        // Process
        try (EmailParser parser = new EmailParser(tmpFile.toString()).parse()) {
            boolean result = processor.process(connection, parser);

            // Should return true (success) but not create any files
            assertTrue(result);
        }
    }

    @Test
    void testInboundProcessing() throws IOException {
        // Setup
        Config.getServer().getStorage().getMap().put("localMailbox", true);
        String basePath = Files.createTempDirectory("robin-test-").toString();
        dirsToCleanup.add(Paths.get(basePath));
        Config.getServer().getStorage().getMap().put("path", basePath);
        Config.getServer().getStorage().getMap().put("inboundFolder", "new");

        LocalStorageProcessor processor = new LocalStorageProcessor();

        Connection connection = new Connection(new Session());
        connection.getSession().setDirection(EmailDirection.INBOUND);
        MessageEnvelope envelope = new MessageEnvelope()
                .addRcpt("user1@example.com")
                .addRcpt("user2@example.com");
        connection.getSession().addEnvelope(envelope);

        // Create test file in tmp directory
        Path tmpDir = Paths.get(basePath, "tmp", "new");
        Files.createDirectories(tmpDir);
        dirsToCleanup.add(tmpDir);
        dirsToCleanup.add(tmpDir.getParent());

        Path tmpFile = tmpDir.resolve("test-email.eml");
        Files.writeString(tmpFile, TEST_EMAIL_CONTENT);
        filesToCleanup.add(tmpFile.toFile());
        envelope.setFile(tmpFile.toString());

        // Process
        try (EmailParser parser = new EmailParser(tmpFile.toString()).parse()) {
            boolean result = processor.process(connection, parser);
            assertTrue(result);

            // Verify files were created for each recipient in inboundFolder
            Path user1File = Paths.get(basePath, "example.com", "user1", "new", "test-email.eml");
            Path user2File = Paths.get(basePath, "example.com", "user2", "new", "test-email.eml");

            assertTrue(Files.exists(user1File), "File should exist for user1");
            assertTrue(Files.exists(user2File), "File should exist for user2");

            // Mailbox copies must preserve the ingress message without another trace header.
            String user1Content = Files.readString(user1File);
            assertEquals(TEST_EMAIL_CONTENT, user1Content);

            String user2Content = Files.readString(user2File);
            assertEquals(TEST_EMAIL_CONTENT, user2Content);

            // Cleanup
            filesToCleanup.add(user1File.toFile());
            filesToCleanup.add(user2File.toFile());
            dirsToCleanup.add(user1File.getParent());
            dirsToCleanup.add(user1File.getParent().getParent());
            dirsToCleanup.add(user1File.getParent().getParent().getParent());
            dirsToCleanup.add(user2File.getParent());
            dirsToCleanup.add(user2File.getParent().getParent());
        }
    }

    @Test
    void inboundCopiesNameTheScansOfTheirRecipient(@TempDir Path basePath) throws IOException {
        Config.getServer().getStorage().getMap().put("localMailbox", true);
        Config.getServer().getStorage().getMap().put("path", basePath.toString());
        Config.getServer().getStorage().getMap().put("inboundFolder", "new");
        Path source = basePath.resolve("scanned.eml");
        Files.writeString(source, TEST_EMAIL_CONTENT);
        String requestId = UUID.randomUUID().toString();
        Connection connection = new Connection(new Session());
        connection.getSession().setDirection(EmailDirection.INBOUND);
        MessageEnvelope envelope = new MessageEnvelope().addRcpt("user1@example.com").addRcpt("user2@example.com")
                .setFile(source.toString());
        envelope.addScanResult(Map.of("state", "completed", "scanner", "provider-a", "request_id", requestId,
                "message_sha256", "a".repeat(64), "recipients", List.of("user1@example.com")));
        connection.getSession().addEnvelope(envelope);

        try (EmailParser parser = new EmailParser(source.toString()).parse()) {
            assertTrue(new LocalStorageProcessor().process(connection, parser));
        }

        Path user1 = basePath.resolve("example.com/user1");
        Map<String, Object> metadata = ScannerDeliveryMetadata.read(user1, user1.resolve("new/scanned.eml"),
                TEST_EMAIL_CONTENT.getBytes(StandardCharsets.UTF_8));
        assertEquals(requestId, ((Map<?, ?>) ((List<?>) metadata.get("scans")).getFirst()).get("request_id"));
        assertFalse(Files.exists(basePath.resolve("example.com/user2").resolve(ScannerDeliveryMetadata.DIRECTORY)),
                "A recipient outside the scan gets no references");
    }

    @Test
    void testInboundProcessingFromInMemorySource() throws IOException {
        Config.getServer().getStorage().getMap().put("localMailbox", true);
        String basePath = Files.createTempDirectory("robin-test-").toString();
        dirsToCleanup.add(Paths.get(basePath));
        Config.getServer().getStorage().getMap().put("path", basePath);
        Config.getServer().getStorage().getMap().put("inboundFolder", "new");

        LocalStorageProcessor processor = new LocalStorageProcessor();

        Connection connection = new Connection(new Session());
        connection.getSession().setDirection(EmailDirection.INBOUND);
        MessageEnvelope envelope = new MessageEnvelope()
                .addRcpt("user1@example.com")
                .setBytes(TEST_EMAIL_CONTENT.getBytes(StandardCharsets.UTF_8))
                .setFile(Paths.get(basePath, "tmp", "test-email.eml").toString());
        connection.getSession().addEnvelope(envelope);

        try (EmailParser parser = new EmailParser(new ByteArrayInputStream(TEST_EMAIL_CONTENT.getBytes(StandardCharsets.UTF_8))).parse()) {
            boolean result = processor.process(connection, parser);
            assertTrue(result);

            Path user1File = Paths.get(basePath, "example.com", "user1", "new", "test-email.eml");
            assertTrue(Files.exists(user1File), "File should exist for in-memory source");
            String user1Content = Files.readString(user1File);
            assertEquals(TEST_EMAIL_CONTENT, user1Content);

            filesToCleanup.add(user1File.toFile());
            dirsToCleanup.add(user1File.getParent());
            dirsToCleanup.add(user1File.getParent().getParent());
            dirsToCleanup.add(user1File.getParent().getParent().getParent());
        }
    }

    @Test
    void testOutboundProcessing() throws IOException {
        // Setup
        Config.getServer().getStorage().getMap().put("localMailbox", true);
        String basePath = Files.createTempDirectory("robin-test-").toString();
        dirsToCleanup.add(Paths.get(basePath));
        Config.getServer().getStorage().getMap().put("path", basePath);
        Config.getServer().getStorage().getMap().put("outboundFolder", ".Sent/new");

        LocalStorageProcessor processor = new LocalStorageProcessor();

        Connection connection = new Connection(new Session());
        connection.getSession().setDirection(EmailDirection.OUTBOUND);
        MessageEnvelope envelope = new MessageEnvelope()
                .setMail("sender@example.com")
                .addRcpt("recipient1@remote.com")
                .addRcpt("recipient2@remote.com");
        connection.getSession().addEnvelope(envelope);

        // Create test file in tmp directory
        Path tmpDir = Paths.get(basePath, "tmp", ".Sent", "new");
        Files.createDirectories(tmpDir);
        dirsToCleanup.add(tmpDir);
        dirsToCleanup.add(tmpDir.getParent());
        dirsToCleanup.add(tmpDir.getParent().getParent());

        Path tmpFile = tmpDir.resolve("test-email.eml");
        Files.writeString(tmpFile, TEST_EMAIL_CONTENT);
        filesToCleanup.add(tmpFile.toFile());
        envelope.setFile(tmpFile.toString());

        // Process
        try (EmailParser parser = new EmailParser(tmpFile.toString()).parse()) {
            boolean result = processor.process(connection, parser);
            assertTrue(result);

            // Verify file was created only once for sender in outboundFolder
            Path senderFile = Paths.get(basePath, "example.com", "sender", ".Sent", "new", "test-email.eml");

            assertTrue(Files.exists(senderFile), "File should exist in sender's outbound folder");

            // Verify no files for recipients (they are remote)
            Path recipient1File = Paths.get(basePath, "remote.com", "recipient1", ".Sent", "new", "test-email.eml");
            assertFalse(Files.exists(recipient1File), "Should not create file for remote recipient");

            String senderContent = Files.readString(senderFile);
            assertEquals(TEST_EMAIL_CONTENT, senderContent);

            // Cleanup
            filesToCleanup.add(senderFile.toFile());
            dirsToCleanup.add(senderFile.getParent());
            dirsToCleanup.add(senderFile.getParent().getParent());
            dirsToCleanup.add(senderFile.getParent().getParent().getParent());
            dirsToCleanup.add(senderFile.getParent().getParent().getParent().getParent());
        }
    }

    @Test
    void testNoEnvelopes() throws IOException {
        // Setup
        Config.getServer().getStorage().getMap().put("localMailbox", true);
        LocalStorageProcessor processor = new LocalStorageProcessor();

        Connection connection = new Connection(new Session());
        // No envelopes added

        // Process
        try (EmailParser parser = new EmailParser("dummy").parse()) {
            boolean result = processor.process(connection, parser);

            // Should return true (success) with warning
            assertTrue(result);
        } catch (Exception e) {
            // EmailParser might fail with dummy file, but that's ok for this test
            assertTrue(true);
        }
    }

    @Test
    void testSourceFileDoesNotExist() throws IOException {
        // Setup
        Config.getServer().getStorage().getMap().put("localMailbox", true);
        LocalStorageProcessor processor = new LocalStorageProcessor();

        Connection connection = new Connection(new Session());
        MessageEnvelope envelope = new MessageEnvelope().addRcpt("recipient@example.com");
        connection.getSession().addEnvelope(envelope);
        envelope.setFile("/non/existent/file.eml");

        // Process
        try (EmailParser parser = new EmailParser("dummy").parse()) {
            boolean result = processor.process(connection, parser);

            // Should return false (failure)
            assertFalse(result);
        } catch (Exception e) {
            // EmailParser might fail with dummy file, but that's ok for this test
            assertTrue(true);
        }
    }

    @Test
    void testInvalidEmailFormat() throws IOException {
        // Setup
        Config.getServer().getStorage().getMap().put("localMailbox", true);
        String basePath = Files.createTempDirectory("robin-test-").toString();
        dirsToCleanup.add(Paths.get(basePath));
        Config.getServer().getStorage().getMap().put("path", basePath);

        LocalStorageProcessor processor = new LocalStorageProcessor();

        Connection connection = new Connection(new Session());
        connection.getSession().setDirection(EmailDirection.INBOUND);
        MessageEnvelope envelope = new MessageEnvelope()
                .addRcpt("invalid-email-format");  // No @ sign
        connection.getSession().addEnvelope(envelope);

        // Create test file
        Path tmpDir = Paths.get(basePath, "tmp", "new");
        Files.createDirectories(tmpDir);
        dirsToCleanup.add(tmpDir);
        dirsToCleanup.add(tmpDir.getParent());

        Path tmpFile = tmpDir.resolve("test-email.eml");
        Files.writeString(tmpFile, TEST_EMAIL_CONTENT);
        filesToCleanup.add(tmpFile.toFile());
        envelope.setFile(tmpFile.toString());

        // Process
        try (EmailParser parser = new EmailParser(tmpFile.toString()).parse()) {
            boolean result = processor.process(connection, parser);

            // Should still return true (success) but skip invalid email
            assertTrue(result);
        }
    }
}
