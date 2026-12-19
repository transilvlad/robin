package com.mimecast.robin.smtp.io;

import com.mimecast.robin.main.Foundation;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.naming.ConfigurationException;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LineInputStreamTest {

    private static LineInputStream stream;

    @BeforeAll
    static void before() throws ConfigurationException {
        Foundation.init("src/test/resources/cfg/");
    }

    @Test
    void readLine() throws IOException {
        Map<Integer, String> lines = new HashMap<>();

        byte[] bytes;
        try (LineInputStream stream = new LineInputStream(
                new BufferedInputStream(new FileInputStream("src/test/resources/mime/lipsum.mixed.eol.eml"), 8192))) {
            while ((bytes = stream.readLine()) != null) {
                lines.put(stream.getLineNumber(), new String(bytes));
            }
        }

        assertEquals(76, lines.size());
        assertEquals("From: <{$MAILFROM}>", lines.get(2).trim());
        assertEquals("To: <{$RCPTTO}>", lines.get(3).trim());
        assertEquals("Subject: Lipsum", lines.get(6).trim());
        assertEquals("Integer at finibus orci.", lines.get(27).trim());
        assertEquals("Content-Transfer-Encoding: 8bit", lines.get(42).trim());
        assertEquals("--MCBoundary11505141140170031--", lines.get(76).trim());
    }

    @Test
    void readLineReturnsALongLineInPartsOfTheMaximumLength() throws IOException {
        try (LineInputStream stream = new LineInputStream(
                new ByteArrayInputStream("abcdefg\r\nhi\r\n".getBytes(StandardCharsets.US_ASCII)), 64)) {
            assertEquals("abc", new String(stream.readLine(3)));
            assertEquals("def", new String(stream.readLine(3)));
            assertEquals("g\r\n", new String(stream.readLine(3)));
            assertEquals("hi\r\n", new String(stream.readLine(4)));
            assertNull(stream.readLine(3));
        }
    }

    @Test
    void readsFailOnceTheDeadlineHasPassed() throws IOException {
        try (LineInputStream stream = new LineInputStream(
                new ByteArrayInputStream("EHLO example.com\r\n".getBytes(StandardCharsets.US_ASCII)), 64)) {
            stream.setDeadline(System.currentTimeMillis() + 60_000);
            assertEquals('E', stream.read());

            stream.setDeadline(System.currentTimeMillis() - 1);
            assertThrows(SocketTimeoutException.class, stream::readLine);
            assertThrows(SocketTimeoutException.class, () -> stream.read(new byte[8], 0, 8));

            stream.setDeadline(0);
            assertEquals("HLO example.com\r\n", new String(stream.readLine()));
        }
    }

    @Test
    void readsThatTimeOutAreRecorded() throws IOException {
        InputStream silent = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new SocketTimeoutException("Read timed out");
            }

            @Override
            public int read(byte[] bytes, int offset, int length) throws IOException {
                throw new SocketTimeoutException("Read timed out");
            }
        };
        try (LineInputStream socket = new LineInputStream(silent, 64);
             LineInputStream deadline = new LineInputStream(
                     new ByteArrayInputStream("EHLO example.com\r\n".getBytes(StandardCharsets.US_ASCII)), 64)) {
            assertFalse(socket.isTimedOut());
            assertThrows(SocketTimeoutException.class, socket::readLine);
            assertTrue(socket.isTimedOut());

            assertEquals("EHLO example.com\r\n", new String(deadline.readLine()));
            assertFalse(deadline.isTimedOut());
            deadline.setDeadline(System.currentTimeMillis() - 1);
            assertThrows(SocketTimeoutException.class, deadline::readLine);
            assertTrue(deadline.isTimedOut());
        }
    }

    @Test
    void lineOutlastingTheStressTimeoutFailsOnlyUnderStress() throws IOException {
        String first = "EHLO example.com\r\n";
        AtomicBoolean stressed = new AtomicBoolean(false);
        // One byte every 20 ms; stress begins while the second line is being read.
        InputStream trickle = new ByteArrayInputStream((first + "MAIL FROM:<john@example.com>\r\n")
                .getBytes(StandardCharsets.US_ASCII)) {
            @Override
            public synchronized int read(byte[] bytes, int offset, int length) {
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                if (pos == first.length() + 5) {
                    stressed.set(true);
                }
                return super.read(bytes, offset, Math.min(1, length));
            }
        };
        try (LineInputStream stream = new LineInputStream(trickle, 64)) {
            stream.setStressTimeout(100, stressed::get);

            assertEquals(first, new String(stream.readLine(), StandardCharsets.US_ASCII));
            LineInputStream.StressTimeoutException e =
                    assertThrows(LineInputStream.StressTimeoutException.class, stream::readLine);
            assertTrue(e.getMessage().contains("under stress"), e.getMessage());
        }
    }
}
