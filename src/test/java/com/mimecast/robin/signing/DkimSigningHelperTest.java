package com.mimecast.robin.signing;

import com.mimecast.robin.main.Config;
import com.mimecast.robin.queue.RelaySession;
import com.mimecast.robin.scanners.DkimSigningLookup;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.session.Session;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DkimSigningHelperTest {
    private static final String MESSAGE = "From: author@example.com\r\nSubject: test\r\n\r\nbody\r\n";

    @TempDir
    Path directory;

    @Test
    void signingOneQueueFileLeavesTheFilesItIsLinkedToUnchanged() throws Exception {
        // Each relay session of a message is queued as a hard link to the received message.
        Path received = Files.writeString(directory.resolve("received.eml"), MESSAGE);
        boolean posix = Files.getFileStore(received).supportsFileAttributeView(PosixFileAttributeView.class);
        if (posix) {
            Files.setPosixFilePermissions(received, PosixFilePermissions.fromString("rw-r-----"));
        }
        Path first = directory.resolve("qeml-first-0.eml");
        Path second = directory.resolve("qeml-second-0.eml");
        try {
            Files.createLink(first, received);
            Files.createLink(second, received);
        } catch (IOException | UnsupportedOperationException e) {
            Assumptions.abort("This file system cannot link files");
        }

        sign(first, "v=1; d=example.com; s=first");
        sign(second, "v=1; d=example.com; s=second");

        assertEquals("DKIM-Signature: v=1; d=example.com; s=first\r\n" + MESSAGE, read(first));
        assertEquals("DKIM-Signature: v=1; d=example.com; s=second\r\n" + MESSAGE, read(second),
                "Each session's file carries only its own signature");
        assertEquals(MESSAGE, read(received), "The received message is left as received");
        if (posix) {
            assertEquals(PosixFilePermissions.fromString("rw-r-----"), Files.getPosixFilePermissions(first),
                    "The signed file keeps the permissions it had");
        }
    }

    @Test
    void aMessageIsNotSignedOrQueuedWhileItsSigningLookupFails() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        Path message = Files.writeString(directory.resolve("qeml-unsigned-0.eml"), MESSAGE);
        RelaySession relaySession = new RelaySession(new Session().addEnvelope(
                new MessageEnvelope().setMail("author@example.com").setFile(message.toString())));

        Map<String, Object> server = Config.getServer().getMap();
        Object rspamd = server.get("rspamd");
        server.put("rspamd", Map.of("dkimSigning", Map.of("enabled", true, "backend", "native",
                "jdbcUrl", "jdbc:postgresql://127.0.0.1:" + closedPort + "/robin", "connectionTimeoutMillis", 500L,
                "keyPath", directory + "/$domain.$selector.key", "signingQuery", "SELECT 1 WHERE ? IS NOT NULL")));
        DkimSigningLookup.close();
        try {
            long started = System.nanoTime();
            IOException failure = assertThrows(IOException.class,
                    () -> DkimSigningHelper.applyDkimSignaturesIfEnabled(relaySession));
            assertTrue(failure.getMessage().contains("example.com"), failure.getMessage());
            assertTrue(System.nanoTime() - started < 5_000_000_000L, "Bounded by the connection timeout");
            assertEquals(MESSAGE, read(message), "Left unsigned, for its sender to retry");
        } finally {
            DkimSigningLookup.close();
            if (rspamd == null) {
                server.remove("rspamd");
            } else {
                server.put("rspamd", rspamd);
            }
        }
    }

    private static void sign(Path file, String signature) throws IOException {
        DkimSigningHelper.prependDkimSignatures(file.toFile(), Files.readAllBytes(file), List.of(signature));
    }

    private static String read(Path file) throws IOException {
        return Files.readString(file, StandardCharsets.US_ASCII);
    }
}
