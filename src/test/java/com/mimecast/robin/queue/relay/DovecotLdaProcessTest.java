package com.mimecast.robin.queue.relay;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An LDA process is written to and read from at once, and ended by its timeout whatever it does.
 */
class DovecotLdaProcessTest {

    private static final int MESSAGE_BYTES = 4 * 1024 * 1024;

    @Test
    void anLdaThatPrintsMuchBeforeReadingItsInputIsNotWaitedOnForever() {
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> {
            var result = DovecotLdaClient.run(stub("chatty"), message(), 25);
            assertEquals(0, result.getKey());
            assertEquals(DovecotLdaClient.MAX_OUTPUT_BYTES, result.getValue().length(), "Only the start is kept");
            assertTrue(result.getValue().startsWith("e"), "Error output comes first");
        });
    }

    @Test
    void anLdaThatNeverReadsItsInputEndsAtItsTimeout() {
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            Process process = stub("deaf");
            long start = System.nanoTime();
            assertNull(DovecotLdaClient.run(process, message(), 2));
            assertTrue(Duration.ofNanos(System.nanoTime() - start).toSeconds() < 10);
            assertTrue(process.waitFor(5, TimeUnit.SECONDS), "The process is ended");
        });
    }

    @Test
    void aMessageThatCannotBeReadIsNotDeliveredCutShort() {
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            InputStream failing = new InputStream() {
                private int sent;

                @Override
                public int read() throws IOException {
                    if (sent++ > 100_000) throw new IOException("Store unreadable");
                    return 'x';
                }
            };
            Process process = stub("reader");
            assertThrows(IOException.class, () -> DovecotLdaClient.run(process, failing, 15));
            assertTrue(process.exitValue() != 0, "The process is ended before its input is closed");
        });
    }

    private static InputStream message() {
        return new ByteArrayInputStream(new byte[MESSAGE_BYTES]);
    }

    private static Process stub(String mode) throws IOException {
        String java = ProcessHandle.current().info().command().orElseThrow();
        return new ProcessBuilder(List.of(java, "-cp", System.getProperty("java.class.path"),
                LdaStub.class.getName(), mode)).start();
    }

    /**
     * Stands in for an LDA binary.
     */
    public static final class LdaStub {
        public static void main(String[] args) throws Exception {
            switch (args[0]) {
                case "chatty" -> {
                    // More than a pipe holds, before any of the input is read.
                    System.err.write("e".repeat(1024 * 1024).getBytes());
                    System.err.flush();
                    System.out.write("o".repeat(1024 * 1024).getBytes());
                    System.out.flush();
                    System.in.transferTo(OutputStream.nullOutputStream());
                }
                case "deaf" -> Thread.sleep(60_000);
                default -> {
                    System.in.transferTo(OutputStream.nullOutputStream());
                    Thread.sleep(2_000);
                }
            }
        }
    }
}
