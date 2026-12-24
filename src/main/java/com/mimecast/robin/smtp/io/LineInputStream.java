package com.mimecast.robin.smtp.io;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.net.SocketTimeoutException;
import java.util.function.BooleanSupplier;

/**
 * Input stream with binary line reading capability.
 *
 * <p>InputStream implementation returns lines with EOL as byte array and counts lines.
 */
public class LineInputStream extends PushbackInputStream {
    private static final Logger log = LogManager.getLogger(LineInputStream.class);

    /**
     * Carrige return byte.
     */
    private static final int CR = 13; // \r

    /**
     * Line feed byte.
     */
    private static final int LF = 10; // \n

    /**
     * Default internal read buffer size (1KB - safe for default pushback buffer).
     * Must be smaller than pushback buffer to avoid "Push back buffer is full" errors.
     */
    private static final int DEFAULT_BUFFER_SIZE = 1024;

    /**
     * Initial line buffer size (typical SMTP line is 78-998 bytes).
     */
    private static final int LINE_BUFFER_INITIAL_SIZE = 1024;

    /**
     * Current line number.
     */
    private int lineNumber = 0;

    /**
     * Pushback buffer size from constructor (used to size internal read buffer).
     */
    private final int pushbackSize;

    /**
     * Internal read buffer for bulk reads.
     * Size is limited to 75% of pushback buffer to ensure unread() always succeeds.
     */
    private final byte[] readBuffer;

    /**
     * Current position in read buffer.
     */
    private int bufferPos = 0;

    /**
     * Number of valid bytes in read buffer.
     */
    private int bufferLimit = 0;

    /**
     * Reusable line buffer to reduce allocations.
     */
    private final ByteArrayOutputStream lineBuffer = new ByteArrayOutputStream(LINE_BUFFER_INITIAL_SIZE);

    /**
     * Flag to prevent recursive buffer pushback when PushbackInputStream delegates between unread() methods.
     * Set to true during unread operations to avoid pushing back buffer data multiple times.
     */
    private boolean inUnreadOperation = false;

    /**
     * Read deadline in epoch milliseconds, 0 for none.
     * <p>A socket timeout bounds each read, not a peer that sends a byte just before every timeout.
     */
    private volatile long deadline = 0;

    /**
     * Longest time in milliseconds to read one line while under stress, 0 for none.
     */
    private volatile long stressTimeout = 0;

    /**
     * Tells if the server is under stress, checked only once a line has taken longer than the stress timeout.
     */
    private volatile BooleanSupplier stressed = () -> false;

    /**
     * When the line being read started, in epoch milliseconds.
     */
    private volatile long lineStarted = 0;

    /**
     * Set while a read waits on the underlying stream.
     */
    private volatile boolean waiting = false;

    /**
     * Set once a read timed out.
     */
    private boolean timedOut = false;

    /**
     * Set once the underlying stream ended or failed otherwise than by timing out.
     */
    private boolean lost = false;

    /**
     * Constructs a new LineInputStream instance.
     * Uses default pushback buffer size (1 byte from PushbackInputStream).
     * For optimal performance, use constructor with explicit size.
     *
     * @param stream InputStream instance.
     */
    public LineInputStream(InputStream stream) {
        super(stream);
        this.pushbackSize = 1; // PushbackInputStream default
        // Use safe default that won't overflow tiny pushback buffer.
        this.readBuffer = new byte[1];
    }

    /**
     * Constructs a new LineInputStream instance with given pushback buffer size.
     * Internal read buffer is sized at 50% of pushback buffer to ensure unread()
     * operations always succeed when pushing back buffered data + caller's line.
     *
     * @param stream InputStream instance.
     * @param size   Pushback buffer size.
     */
    public LineInputStream(InputStream stream, int size) {
        super(stream, size);
        this.pushbackSize = size;
        // Size read buffer to 50% of pushback buffer for safety margin.
        // This ensures we can always push back: unprocessed buffer data + caller's line.
        // Example: 1024 byte pushback → 512 byte read buffer, leaving 512 bytes for caller.
        int bufferSize = Math.max(256, size / 2);
        this.readBuffer = new byte[bufferSize];
    }

    /**
     * Gets line number.
     *
     * @return Line number.
     */
    public int getLineNumber() {
        return lineNumber;
    }

    /**
     * Sets read deadline.
     * <p>Reads that start after it, and line reads that end after it, fail with a SocketTimeoutException.
     *
     * @param deadline Deadline in epoch milliseconds, 0 for none.
     */
    public void setDeadline(long deadline) {
        this.deadline = deadline;
    }

    /**
     * Gets read deadline.
     *
     * @return Deadline in epoch milliseconds, 0 for none.
     */
    public long getDeadline() {
        return deadline;
    }

    /**
     * Tells if a read timed out, by its socket timeout, the deadline or the stress timeout.
     *
     * @return True once a read timed out.
     */
    public boolean isTimedOut() {
        return timedOut;
    }

    /**
     * Tells if the underlying stream ended or failed otherwise than by timing out, so its peer is gone.
     *
     * @return True once nothing more can be read.
     */
    public boolean isLost() {
        return lost;
    }

    /**
     * Sets a shorter time to read each line in, which applies only while the server is under stress.
     * <p>Stress is checked at every read, so a line that started before the stress is cut short too.
     * Bulk reads, such as of a BDAT chunk, are not bounded by it.
     *
     * @param timeout  Time in milliseconds, 0 for none.
     * @param stressed Tells if the server is under stress.
     */
    public void setStressTimeout(long timeout, BooleanSupplier stressed) {
        this.stressTimeout = timeout;
        this.stressed = stressed;
    }

    /**
     * Gets the stress timeout.
     *
     * @return Time in milliseconds, 0 for none.
     */
    public long getStressTimeout() {
        return stressTimeout;
    }

    /**
     * Tells if a read has waited on the underlying stream past the read deadline or, for a line
     * while the server is under stress, the stress timeout.
     * <p>Asked from another thread, as a read checks neither while it waits.
     *
     * @param line        True for a read of lines, which the stress timeout applies to.
     * @param graceMillis Time in milliseconds the read may be past either.
     * @return True if the read waited too long.
     */
    public boolean isOverdue(boolean line, long graceMillis) {
        return waiting && (deadline > 0 && System.currentTimeMillis() - graceMillis > deadline
                || line && isPastStressTimeout(graceMillis));
    }

    /**
     * Tells if the line being read is past the stress timeout while the server is under stress.
     *
     * @param graceMillis Time in milliseconds the line may be past the stress timeout.
     * @return True if the line took too long.
     */
    private boolean isPastStressTimeout(long graceMillis) {
        return stressTimeout > 0 && System.currentTimeMillis() - lineStarted > stressTimeout + graceMillis
                && stressed.getAsBoolean();
    }

    /**
     * Checks the stress timeout of the line being read.
     *
     * @throws StressTimeoutException Line took too long while the server is under stress.
     */
    private void checkStressTimeout() throws StressTimeoutException {
        if (isPastStressTimeout(0)) {
            timedOut = true;
            throw new StressTimeoutException("Line not read within " + stressTimeout + " ms while the server is under stress");
        }
    }

    /**
     * Checks read deadline.
     *
     * @throws SocketTimeoutException Deadline passed.
     */
    private void checkDeadline() throws SocketTimeoutException {
        if (deadline > 0 && System.currentTimeMillis() > deadline) {
            timedOut = true;
            throw new SocketTimeoutException("Read deadline exceeded");
        }
    }

    /**
     * Reads from the pushback buffer and the underlying stream, recording a read that timed out.
     *
     * @param b    Destination byte array.
     * @param off  Offset.
     * @param len  Length.
     * @param line True when reading a line, which the stress timeout applies to.
     * @return Number of bytes read or -1 if end of stream.
     * @throws IOException Unable to read.
     */
    private int readStream(byte[] b, int off, int len, boolean line) throws IOException {
        waiting = true;
        try {
            int read = super.read(b, off, len);
            if (read < 0) {
                lost = true;
            }
            return read;
        } catch (SocketTimeoutException e) {
            timedOut = true;
            throw e;
        } catch (IOException e) {
            // A read left waiting past its deadline or stress timeout is ended by closing its connection.
            checkDeadline();
            if (line) {
                checkStressTimeout();
            }
            lost = true;
            throw e;
        } finally {
            waiting = false;
        }
    }

    /**
     * Read line as byte array.
     *
     * <p>Optimized implementation uses internal buffering to reduce overhead.
     * Falls back to per-byte reading if pushback buffer is active (after unread()).
     *
     * @return Byte array.
     * @throws IOException Unable to read.
     */
    public byte[] readLine() throws IOException {
        return readLine(Integer.MAX_VALUE);
    }

    /**
     * Read line of at most the given length as byte array.
     *
     * <p>A longer line is returned in parts of maxLength bytes, without line ending, so a caller
     * that limits line length can refuse it without buffering it whole.
     *
     * @param maxLength Maximum number of bytes to return, line ending included.
     * @return Byte array.
     * @throws IOException Unable to read.
     */
    @SuppressWarnings({"squid:S1168", "squid:S135"})
    public byte[] readLine(int maxLength) throws IOException {
        checkDeadline();
        lineStarted = System.currentTimeMillis();

        // Reset reusable line buffer.
        lineBuffer.reset();

        boolean foundCR = false;
        int intByte;

        // Main reading loop - uses buffered reads when possible.
        while (true) {
            // Refill internal buffer if needed.
            if (bufferPos >= bufferLimit) {
                bufferLimit = readStream(readBuffer, 0, readBuffer.length, true);
                bufferPos = 0;
                checkDeadline();
                checkStressTimeout();

                // End of stream.
                if (bufferLimit == -1) {
                    break;
                }
            }

            // Process bytes from internal buffer.
            while (bufferPos < bufferLimit) {
                intByte = readBuffer[bufferPos++] & 0xFF;

                // Have CR but LF doesn't follow - unread byte and return what is read so far.
                if (foundCR && intByte != LF) {
                    // Push back the byte by adjusting buffer position.
                    bufferPos--;
                    lineNumber++;
                    return lineBuffer.toByteArray();
                }

                // Line is at its maximum length - unread byte and return the part read so far.
                if (lineBuffer.size() >= maxLength) {
                    bufferPos--;
                    lineNumber++;
                    return lineBuffer.toByteArray();
                }

                // CR is recorded and read continues in hope of finding LF next.
                foundCR = foundCR || intByte == CR;

                // LF will instantly terminate the read and return.
                if (intByte == LF) {
                    lineBuffer.write(intByte);
                    lineNumber++;
                    return lineBuffer.toByteArray();
                }

                lineBuffer.write(intByte);
            }
        }

        // Return null if nothing was read.
        if (lineBuffer.size() == 0) {
            return null;
        }

        lineNumber++;
        return lineBuffer.toByteArray();
    }

    /**
     * Overrides read() to use internal buffer when possible.
     *
     * <p>Maintains compatibility with PushbackInputStream functionality.
     *
     * @return Byte read or -1 if end of stream.
     * @throws IOException Unable to read.
     */
    @Override
    public int read() throws IOException {
        checkDeadline();

        // Use internal buffer if available.
        if (bufferPos < bufferLimit) {
            return readBuffer[bufferPos++] & 0xFF;
        }

        // Refill buffer.
        bufferLimit = readStream(readBuffer, 0, readBuffer.length, false);
        bufferPos = 0;

        if (bufferLimit == -1) {
            return -1;
        }

        return readBuffer[bufferPos++] & 0xFF;
    }

    /**
     * Overrides bulk read() to drain the internal buffer first.
     *
     * <p>CRITICAL: Without this override, PushbackInputStream would read directly
     * from the underlying stream, skipping bytes already held in the internal
     * read buffer and corrupting the stream order.
     *
     * @param b   Destination byte array.
     * @param off Offset.
     * @param len Length.
     * @return Number of bytes read or -1 if end of stream.
     * @throws IOException Unable to read.
     */
    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        if (len == 0) {
            return 0;
        }
        checkDeadline();

        // Serve from internal buffer if available.
        if (bufferPos < bufferLimit) {
            int available = bufferLimit - bufferPos;
            int toCopy = Math.min(available, len);
            System.arraycopy(readBuffer, bufferPos, b, off, toCopy);
            bufferPos += toCopy;
            return toCopy;
        }

        // Internal buffer empty - delegate to PushbackInputStream (pushback buffer + underlying stream).
        return readStream(b, off, len, false);
    }

    /**
     * Overrides unread() to preserve internal buffer state.
     *
     * <p>CRITICAL: Before pushing back requested bytes, must first push back any
     * unprocessed data from internal buffer. Otherwise that data is lost forever,
     * causing MIME parts and boundaries to be missed during parsing.
     *
     * @param b Byte to unread.
     * @throws IOException Unable to unread.
     */
    @Override
    public void unread(int b) throws IOException {
        // Prevent recursive buffer pushback when called as delegate from PushbackInputStream.
        if (!inUnreadOperation) {
            inUnreadOperation = true;
            try {
                // Push back unprocessed buffer data first, then requested byte.
                if (bufferPos < bufferLimit) {
                    super.unread(readBuffer, bufferPos, bufferLimit - bufferPos);
                }
                super.unread(b);

                // Invalidate internal buffer.
                bufferPos = 0;
                bufferLimit = 0;
            } finally {
                inUnreadOperation = false;
            }
        } else {
            // Called recursively - just delegate without buffer management.
            super.unread(b);
        }
    }

    /**
     * Overrides unread() to preserve internal buffer state.
     *
     * <p>CRITICAL: Before pushing back requested bytes, must first push back any
     * unprocessed data from internal buffer. Otherwise that data is lost forever,
     * causing MIME parts and boundaries to be missed during parsing.
     *
     * @param b Byte array to unread.
     * @throws IOException Unable to unread.
     */
    @Override
    public void unread(byte[] b) throws IOException {
        // Prevent recursive buffer pushback when called as delegate from PushbackInputStream.
        if (!inUnreadOperation) {
            inUnreadOperation = true;
            try {
                // Push back unprocessed buffer data first, then requested bytes.
                if (bufferPos < bufferLimit) {
                    super.unread(readBuffer, bufferPos, bufferLimit - bufferPos);
                }
                super.unread(b);

                // Invalidate internal buffer.
                bufferPos = 0;
                bufferLimit = 0;
            } finally {
                inUnreadOperation = false;
            }
        } else {
            // Called recursively - just delegate without buffer management.
            super.unread(b);
        }
    }

    /**
     * Overrides unread() to preserve internal buffer state.
     *
     * <p>CRITICAL: Before pushing back requested bytes, must first push back any
     * unprocessed data from internal buffer. Otherwise that data is lost forever,
     * causing MIME parts and boundaries to be missed during parsing.
     *
     * @param b   Byte array to unread.
     * @param off Offset.
     * @param len Length.
     * @throws IOException Unable to unread.
     */
    @Override
    public void unread(byte[] b, int off, int len) throws IOException {
        // Prevent recursive buffer pushback when called as delegate from PushbackInputStream.
        if (!inUnreadOperation) {
            inUnreadOperation = true;
            try {
                // Push back unprocessed buffer data first, then requested bytes.
                if (bufferPos < bufferLimit) {
                    super.unread(readBuffer, bufferPos, bufferLimit - bufferPos);
                }
                super.unread(b, off, len);

                // Invalidate internal buffer.
                bufferPos = 0;
                bufferLimit = 0;
            } finally {
                inUnreadOperation = false;
            }
        } else {
            // Called recursively - just delegate without buffer management.
            super.unread(b, off, len);
        }
    }

    /**
     * Read timed out while the server is under stress.
     */
    public static class StressTimeoutException extends SocketTimeoutException {

        /**
         * Constructs a new StressTimeoutException instance with given message.
         *
         * @param message Message.
         */
        public StressTimeoutException(String message) {
            super(message);
        }
    }
}
