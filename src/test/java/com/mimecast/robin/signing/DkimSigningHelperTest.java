package com.mimecast.robin.signing;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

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

    private static void sign(Path file, String signature) throws IOException {
        DkimSigningHelper.prependDkimSignatures(file.toFile(), Files.readAllBytes(file), List.of(signature));
    }

    private static String read(Path file) throws IOException {
        return Files.readString(file, StandardCharsets.US_ASCII);
    }
}
