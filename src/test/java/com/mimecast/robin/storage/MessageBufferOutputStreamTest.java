package com.mimecast.robin.storage;

import com.mimecast.robin.smtp.MessageSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class MessageBufferOutputStreamTest {
    @TempDir
    Path tempDir;

    @Test
    void thresholdSpillBatchesWritesAndExposesCurrentContents() throws IOException {
        Path file = tempDir.resolve("message.eml");
        MessageBufferOutputStream buffer = new MessageBufferOutputStream(4, file);
        buffer.write("abcd".getBytes(StandardCharsets.US_ASCII));
        assertFalse(buffer.isSpilledToFile());

        buffer.write('e');
        assertTrue(buffer.isSpilledToFile());
        assertEquals(5, buffer.size());
        assertEquals(0, Files.size(file));

        MessageSource source = buffer.toMessageSource();
        try {
            assertEquals("abcde", new String(source.readAllBytes(), StandardCharsets.US_ASCII));
            buffer.write('f');
            buffer.flush();
            assertEquals("abcdef", Files.readString(file, StandardCharsets.US_ASCII));
            buffer.close();
            assertEquals("abcdef", new String(source.readAllBytes(), StandardCharsets.US_ASCII));
        } finally {
            buffer.close();
            source.release();
        }
        assertFalse(Files.exists(file));
    }

    @Test
    void forcedSpillAfterCloseClosesTheNewFileStream() throws Exception {
        Path file = tempDir.resolve("message.eml");
        MessageBufferOutputStream buffer = new MessageBufferOutputStream(100, file);
        buffer.write("message".getBytes(StandardCharsets.US_ASCII));
        buffer.close();

        buffer.forceSpillToFile();
        buffer.flush();
        buffer.close();

        assertTrue(buffer.isSpilledToFile());
        assertEquals("message", Files.readString(file, StandardCharsets.US_ASCII));
        assertThrows(IOException.class, () -> buffer.write('x'));

        Field active = MessageBufferOutputStream.class.getDeclaredField("activeStream");
        active.setAccessible(true);
        OutputStream fileStream = (OutputStream) active.get(buffer);
        try {
            assertThrows(IOException.class, () -> fileStream.write(new byte[8193]));
        } finally {
            fileStream.close();
        }
    }

    @Test
    void forcedSpillWhileOpenRemainsWritable() throws IOException {
        Path file = tempDir.resolve("message.eml");
        MessageBufferOutputStream buffer = new MessageBufferOutputStream(100, file);
        buffer.write("before".getBytes(StandardCharsets.US_ASCII));
        buffer.forceSpillToFile();
        buffer.write(" after".getBytes(StandardCharsets.US_ASCII));

        MessageSource source = buffer.toMessageSource();
        try {
            assertEquals("before after", new String(source.readAllBytes(), StandardCharsets.US_ASCII));
        } finally {
            buffer.close();
            source.release();
        }
        assertFalse(Files.exists(file));
    }

    @Test
    void spillFailureLeavesTheOriginalMemoryContentsAvailable() throws IOException {
        MessageBufferOutputStream buffer = new MessageBufferOutputStream(1, tempDir);
        buffer.write('a');

        assertThrows(IOException.class, () -> buffer.write('b'));
        assertFalse(buffer.isSpilledToFile());
        assertEquals(1, buffer.size());
        assertEquals("a", new String(buffer.toMessageSource().readAllBytes(), StandardCharsets.US_ASCII));
        buffer.close();
    }

    @Test
    void fileBackedSourceReportsFlushFailure() throws Exception {
        Path file = tempDir.resolve("message.eml");
        MessageBufferOutputStream buffer = new MessageBufferOutputStream(0, file);
        buffer.write('a');
        Field active = MessageBufferOutputStream.class.getDeclaredField("activeStream");
        active.setAccessible(true);
        OutputStream fileStream = (OutputStream) active.get(buffer);
        active.set(buffer, new FilterOutputStream(fileStream) {
            @Override
            public void flush() throws IOException {
                throw new IOException("flush failed");
            }
        });
        try {
            UncheckedIOException failure = assertThrows(UncheckedIOException.class, buffer::toMessageSource);
            assertEquals("flush failed", failure.getCause().getMessage());
        } finally {
            active.set(buffer, fileStream);
            buffer.close();
            Files.deleteIfExists(file);
        }
    }
}
