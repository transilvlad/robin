package com.mimecast.robin.smtp.connection;

import com.mimecast.robin.main.Factories;
import com.mimecast.robin.mime.HeaderFraming;
import com.mimecast.robin.smtp.SmtpResponses;
import com.mimecast.robin.smtp.io.LineInputStream;
import com.mimecast.robin.smtp.io.SlowOutputStream;
import com.mimecast.robin.smtp.security.SecurityPolicy;
import com.mimecast.robin.smtp.security.SlowTransferOutputStream;
import com.mimecast.robin.util.Random;
import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import javax.naming.LimitExceededException;
import javax.net.ssl.SSLSocket;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * SMTP foundation for socket reads and writes.
 *
 * <p>Provides basic socket functionalities for building SMTP servers and clients.
 *
 * @see Connection
 * @see <a href="https://tools.ietf.org/html/rfc5321">RFC 5321</a>
 */
public abstract class SmtpFoundation {
    private static final Logger log = LogManager.getLogger(SmtpFoundation.class);

    /**
     * Socket default timeout in milliseconds.
     */
    public static final int DEFAULTTIMEOUT = 30000;

    /**
     * Socket extended timeout in milliseconds.
     * <p>Used for extendedRead().
     * <p>Handy for SMTP DATA and BDAT extensions.
     */
    public static final int EXTENDEDTIMEOUT = 120000;

    /**
     * Longest command line the server reads, line ending included.
     * <p>RFC 4954 allows an AUTH command line or response of 12288 octets; other commands
     * are held to the same bound rather than the 512 octets of RFC 5321 4.5.3.1.4.
     */
    public static final int COMMAND_LINE_LIMIT = 12288;

    /**
     * Longest DATA line the server reads, line ending included.
     * <p>Lenient beyond the 1000 octets of RFC 5321 4.5.3.1.6, but bounded.
     */
    public static final int DATA_LINE_LIMIT = 65536;

    /**
     * Most bytes in one reply read from a remote server.
     */
    public static final int REPLY_SIZE_LIMIT = 65536;

    /**
     * Most lines in one reply read from a remote server.
     */
    public static final int REPLY_LINES_LIMIT = 100;

    /**
     * Longest logged line, longer ones are abbreviated.
     */
    private static final int LOG_LINE_LIMIT = 1024;

    /**
     * Socket instance.
     */
    Socket socket;

    /**
     * Socket under the TLS one, once TLS started.
     */
    private Socket transport;

    /**
     * Socket input stream container.
     */
    LineInputStream inc;

    /**
     * Socket output stream container.
     */
    DataOutputStream out;

    /**
     * Default TLS protocols supported as string array.
     */
    private String[] protocols;

    /**
     * Default TLS cipher suites supported as string array.
     */
    private String[] ciphers;

    /**
     * Log DATA/BDAT payload.
     */
    protected boolean logData = true;

    /**
     * Set true by a storage processor that has already written its own terminal
     * SMTP response (e.g. SpamStorageProcessor writing 541, AVStorageProcessor
     * writing 550). ServerData reads this after storageClient.save() returns
     * false and skips its fallback 451 to avoid emitting a duplicate reply.
     */
    private boolean smtpResponseSent = false;

    /**
     * Set by {@link #refuseAndClose(String)}.
     */
    private boolean refused = false;

    /**
     * Constants.
     */
    private static final Charset UTF_8 = StandardCharsets.UTF_8;
    private static final int DASH = 45;
    private static final String LOG_WRITE = ">> {}";
    private static final byte[] CRLF = {'\r', '\n'};
    private static final byte[] DOT_CRLF = {'.', '\r', '\n'};

    /**
     * Longest time in milliseconds and most bytes read and dropped before closing a refused connection.
     */
    private static final int DRAIN_TIMEOUT = 5000;
    private static final long DRAIN_LIMIT = 1024 * 1024;

    /**
     * How long in milliseconds a read may be past its deadline or stress timeout before its
     * connection is closed, so a read the peer still sends for ends by itself first and the peer
     * is sent a reply.
     */
    private static final int OVERDUE_GRACE = 1000;

    /**
     * Closes the connections of work past its deadline.
     */
    static final ScheduledThreadPoolExecutor DEADLINES = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().name("robin-connection-deadline").daemon().factory());

    static {
        // A deadline that was cancelled is not kept until its time.
        DEADLINES.setRemoveOnCancelPolicy(true);
    }

    /**
     * Logged and recorded in place of credentials.
     */
    public static final String MASK = "****";

    /**
     * AUTH command with an initial response, which carries credentials, in every form the server
     * takes as one: it trims a command and splits it on spaces, colons and equals signs.
     */
    private static final Pattern AUTH_INITIAL_RESPONSE =
            Pattern.compile("^([\\x00-\\x20]*AUTH[\\s:=]+[^\\s:=]+)[\\s:=]+[^\\s:=].*",
                    Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    /**
     * @param timeout Time in milliseconds.
     * @throws IOException Unable to communicate.
     */
    public void setTimeout(int timeout) throws IOException {
        // A refusal may have closed the socket already.
        if (socket != null && !socket.isClosed()) {
            socket.setSoTimeout(timeout);
        }
    }

    /**
     * Sets a deadline for reads from the socket, on top of the per-read socket timeout.
     *
     * @param deadline Deadline in epoch milliseconds, 0 for none.
     */
    public void setReadDeadline(long deadline) {
        if (inc != null) {
            inc.setDeadline(deadline);
        }
    }

    /**
     * Tells if a failure is a read from the peer timing out, not a timeout talking to storage, a scanner or a proxy.
     *
     * @param e Failure.
     * @return True if the peer was too slow to send.
     */
    public boolean isReadTimeout(Exception e) {
        return e instanceof SocketTimeoutException && inc != null && inc.isTimedOut();
    }

    /**
     * Tells if the peer stopped sending, by closing its side or by a failure of the connection.
     *
     * @return True once nothing more can be read from the peer.
     */
    public boolean isPeerLost() {
        return inc != null && inc.isLost();
    }

    /**
     * Sets a shorter time to read each line in, which applies only while the server is under stress.
     *
     * @param timeout  Time in milliseconds, 0 for none.
     * @param stressed Tells if the server is under stress.
     * @see LineInputStream#setStressTimeout(long, BooleanSupplier)
     */
    public void setStressTimeout(long timeout, BooleanSupplier stressed) {
        if (inc != null) {
            inc.setStressTimeout(timeout, stressed);
        }
    }

    /**
     * Marks that a storage processor has already written its own terminal SMTP
     * response for the current envelope. ServerData checks this flag before
     * emitting its fallback 451 on save() failure to avoid double replies.
     */
    public void markSmtpResponseSent() {
        this.smtpResponseSent = true;
    }

    /**
     * @return true if a terminal SMTP response has already been sent by a
     *         storage processor since the flag was last reset.
     */
    public boolean isSmtpResponseSent() {
        return smtpResponseSent;
    }

    /**
     * Resets the smtpResponseSent flag. Called at the start of DATA/BDAT
     * processing so the flag scope is one envelope at a time.
     */
    public void resetSmtpResponseSent() {
        this.smtpResponseSent = false;
    }

    /**
     * Sets TLS protocols supported.
     *
     * @param protocols Protocols list.
     */
    public void setProtocols(String[] protocols) {
        this.protocols = protocols;
    }

    /**
     * Sets TLS ciphers supported.
     *
     * @param ciphers Cipher suites list.
     */
    public void setCiphers(String[] ciphers) {
        this.ciphers = ciphers;
    }

    /**
     * Gets TLS protocol used if TLS negociated.
     *
     * @return Protocol string.
     */
    public String getProtocol() {
        return socket instanceof SSLSocket ? ((SSLSocket) socket).getSession().getProtocol() : "";
    }

    /**
     * Gets TLS cipher suite used if TLS negociated.
     *
     * @return Cipher suite string.
     */
    public String getCipherSuite() {
        return socket instanceof SSLSocket ? ((SSLSocket) socket).getSession().getCipherSuite() : "";
    }

    /**
     * Read from socket without expecting a particular response code.
     *
     * @return String read from buffer.
     * @throws IOException Unable to communicate.
     */
    public String read() throws IOException {
        return read("");
    }

    /**
     * Read from socket expecting a particular response code.
     *
     * @param expectedCode Expected SMTP response code.
     * @return String read from buffer.
     * @throws IOException Unable to communicate.
     */
    public String read(String expectedCode) throws IOException {
        StringBuilder received = new StringBuilder();
        String receivedCode = "";

        ScheduledFuture<?> watchdog = watchRead(true);
        try {
            byte[] read;
            int size = 0;
            int lines = 0;
            boolean complete = false;
            // A hostile server must not make the reply grow without bound.
            while ((read = readLine(REPLY_SIZE_LIMIT - size, null)) != null) {
                size += read.length;
                if (++lines > REPLY_LINES_LIMIT) {
                    throw new IOException("Reply has more than " + REPLY_LINES_LIMIT + " lines");
                }

                // Decode the line once instead of three times.
                String line = new String(read, UTF_8);
                log.info("<< {}", logLine(line));

                if (expectedCode.length() == 3) {
                    receivedCode = StringUtils.left(line.trim(), expectedCode.length());
                }
                received.append(line);

                if (isSmtpStop(read)) {
                    complete = true;
                    break;
                }
            }
            // The lines so far say nothing of the reply's last line, which is the one that counts.
            if (!complete && lines > 0) {
                throw new IOException("Connection closed in the middle of a reply");
            }
        } catch (IOException e) {
            log.info("Error reading: {}", e.getMessage());
            throw e;
        } finally {
            cancel(watchdog);
        }

        if (expectedCode.length() == 3 && !expectedCode.equalsIgnoreCase(receivedCode)) {
            if (receivedCode.trim().length() == 0) {
                log.warn("Error no response received but expected {}.", expectedCode);
            } else {
                log.info("Error response code was {} but expected {}.", receivedCode, expectedCode);
            }
        }

        return received.toString();
    }

    /**
     * Read one command line from the client.
     * <p>Unlike {@link #read()}, a line with a dash after its first three characters is not
     * joined with the next one: continuation lines belong to replies, not commands.
     *
     * @return Line read, or empty string at end of stream.
     * @throws SmtpProtocolException Line longer than {@link #COMMAND_LINE_LIMIT}.
     * @throws IOException           Unable to communicate.
     */
    public String readCommand() throws IOException {
        return readCommand(false);
    }

    /**
     * Read one command line from the client, logging it masked when it carries credentials.
     *
     * @param secret True for an AUTH payload line, logged entirely masked.
     * @return Line read, or empty string at end of stream.
     * @throws SmtpProtocolException Line longer than {@link #COMMAND_LINE_LIMIT}.
     * @throws IOException           Unable to communicate.
     */
    public String readCommand(boolean secret) throws IOException {
        ScheduledFuture<?> watchdog = watchRead(true);
        try {
            byte[] read = readLine(COMMAND_LINE_LIMIT, SmtpResponses.LINE_TOO_LONG_500);
            if (read == null) {
                return "";
            }

            String line = new String(read, UTF_8);
            log.info("<< {}", secret ? MASK : mask(logLine(line)));
            return line;
        } catch (IOException e) {
            log.info("Error reading: {}", e.getMessage());
            throw e;
        } finally {
            cancel(watchdog);
        }
    }

    /**
     * Read one line of at most the given length, line ending included.
     *
     * @param limit    Maximum line length.
     * @param response SMTP reply to send for a longer line, or null when reading replies.
     * @return Byte array, or null at end of stream.
     * @throws SmtpProtocolException Line longer than the limit, with a reply to send for it.
     * @throws IOException           Unable to communicate, or a reply longer than the limit.
     */
    private byte[] readLine(int limit, String response) throws IOException {
        byte[] line = inc.readLine(limit + 1);
        if (line != null && line.length > limit) {
            throw response != null ? new SmtpProtocolException(response)
                    : new IOException("Reply longer than " + REPLY_SIZE_LIMIT + " bytes");
        }
        return line;
    }

    /**
     * Abbreviates a line for logging.
     *
     * @param line Line read.
     * @return Line without line ending, abbreviated to {@link #LOG_LINE_LIMIT} characters.
     */
    private static String logLine(String line) {
        return StringUtils.abbreviate(StringUtils.stripEnd(line, null), LOG_LINE_LIMIT);
    }

    /**
     * Masks the initial response of an AUTH command for logging or recording.
     *
     * @param line Command line.
     * @return Line with any AUTH initial response replaced by {@link #MASK}.
     */
    public static String mask(String line) {
        return AUTH_INITIAL_RESPONSE.matcher(line).replaceFirst("$1 " + MASK);
    }

    /**
     * Check for SMTP multiline last line.
     *
     * @param bytes Byte array.
     * @return True if last line.
     */
    private boolean isSmtpStop(byte[] bytes) {
        return bytes.length < 4 || bytes[3] != DASH;
    }

    /**
     * Read fixed number of bytes from socket.
     *
     * @param bytesToRead  Number of bytes to read.
     * @param outputStream OutputStream instance.
     * @throws IOException Unable to communicate.
     */
    public void readBytes(int bytesToRead, OutputStream outputStream) throws IOException {
        byte[] buffer = new byte[Math.min(65536, Math.max(1, bytesToRead))];
        int remaining = bytesToRead;
        ScheduledFuture<?> watchdog = watchRead(false);
        try {
            while (remaining > 0) {
                int read = inc.read(buffer, 0, Math.min(buffer.length, remaining));
                if (read == -1) {
                    throw new EOFException("Unexpected end of stream with " + remaining + " bytes left to read");
                }
                outputStream.write(buffer, 0, read);
                remaining -= read;
            }
        } finally {
            cancel(watchdog);
        }
    }

    /**
     * Read multiline data from socket to given output stream.
     * <p>To remove the &lt;CRLF&gt;.&lt;CRLF&gt; terminator we need to keep EOL's.
     * <p>This lets us check previous line endings + current line for the terminator as per RFC 5321.
     *
     * @param out OutputStream instance.
     * @param emailSizeLimit Email size limit.
     * @throws IOException Unable to communicate.
     * @throws LimitExceededException Email size limit exceeded.
     */
    public void readMultiline(OutputStream out, int emailSizeLimit) throws IOException, LimitExceededException {
        readMultiline(out, emailSizeLimit, null);
    }

    /**
     * Reads DATA with optional raw header validation before removing the transport terminator.
     *
     * @param out Receipt destination.
     * @param emailSizeLimit Existing DATA byte limit.
     * @param framing Header validator, or null for general multiline protocol input.
     * @throws IOException Invalid framing or communication failure.
     * @throws LimitExceededException Message size limit exceeded.
     */
    public void readMultiline(OutputStream out, int emailSizeLimit, HeaderFraming framing)
            throws IOException, LimitExceededException {
        ScheduledFuture<?> watchdog = watchRead(true);
        try {
            byte[] read;
            byte[] eol = new byte[0];
            long totalLength = 0;
            // A message refused while it arrives is read to its end and dropped, so the reply
            // follows the end of DATA and the client reads it rather than losing the connection.
            // A rest longer than the size limit, or than DRAIN_LIMIT if more, is left unread instead.
            Exception refusal = null;
            long dropped = 0;
            long dropLimit = Math.max(emailSizeLimit, DRAIN_LIMIT);
            while ((read = readLine(DATA_LINE_LIMIT, SmtpResponses.LINE_TOO_LONG_554)) != null) {
                // Only <CRLF>.<CRLF> ends DATA (RFC 5321 4.1.1.4); the CRLF of the DATA command precedes the first line.
                // Lenient servers also end DATA on a lone dot next to a bare CR or LF, so such a line
                // is refused: passed on, it would let a second message be smuggled past them.
                if (isDotLine(read)) {
                    if (Arrays.equals(eol.length == 0 ? CRLF : eol, CRLF) && Arrays.equals(read, DOT_CRLF)) {
                        if (refusal instanceof LimitExceededException limit) throw limit;
                        if (refusal instanceof IOException failure) throw failure;
                        if (framing != null) framing.finish();
                        return;
                    }
                    throw new SmtpProtocolException(SmtpResponses.BARE_LINE_ENDING_DOT_554);
                }

                // Dot unstuffing (RFC 5321 4.5.2), only at a line start: a bare CR does not end a line.
                boolean lineStart = eol.length == 0 || eol[eol.length - 1] == '\n';
                int offset = lineStart && read.length > 0 && read[0] == '.' ? 1 : 0;

                // The message size counts neither stuffed dots nor the terminator (RFC 1870).
                totalLength += read.length - offset;
                if (refusal == null && totalLength > emailSizeLimit) {
                    refusal = new LimitExceededException("Email size limit exceeded.");
                }

                byte[] previousEol = eol;
                eol = getEol(read);
                if (refusal == null) {
                    try {
                        if (framing != null) framing.accept(read, offset, read.length - offset);

                        // Write previous EOL if any, then the line without EOL, avoiding a per-line array copy.
                        out.write(previousEol);
                        out.write(read, offset, read.length - eol.length - offset);
                    } catch (IOException e) {
                        // Ambiguous header framing and a slow client are not read any further.
                        if (e instanceof HeaderFraming.InvalidHeaderException
                                || out instanceof SlowTransferOutputStream slow && slow.isSlowTransferDetected()) {
                            throw e;
                        }
                        refusal = e;
                    }
                } else {
                    // Dropped data is held to the transfer limits as stored data is.
                    if (out instanceof SlowTransferOutputStream slow) slow.skip(read.length);
                    dropped += read.length;
                    if (dropped > dropLimit) {
                        throw new SmtpProtocolException(String.format(refusal instanceof LimitExceededException
                                ? SmtpResponses.MESSAGE_SIZE_LIMIT_EXCEEDED_552 : SmtpResponses.INTERNAL_ERROR_451, getUid()));
                    }
                }
            }
            // A message cut short must not be accepted as complete.
            throw new EOFException("Connection closed before end of DATA");
        } catch (IOException e) {
            log.info("Error reading: {}", e.getMessage());
            throw e;
        } finally {
            cancel(watchdog);
        }
    }

    /**
     * Is dot line.
     * <p>Checks if the given line holds only a dot and its line ending (CR, LF or CRLF).
     *
     * @param line Line bytes.
     * @return Boolean.
     */
    private static boolean isDotLine(byte[] line) {
        return line.length == 3 ? Arrays.equals(line, DOT_CRLF)
                : line.length == 2 && line[0] == '.' && (line[1] == '\r' || line[1] == '\n');
    }

    /**
     * Gets EOL.
     * <p>Gets EOL bytes from given byte array.
     *
     * @param bytes Byte array.
     * @return Byte array.
     */
    public byte[] getEol(byte[] bytes) {
        byte[] eol = new byte[0];

        if (bytes.length != 0) {
            byte two = 0;
            byte one = bytes[bytes.length - 1];

            if (bytes.length > 1) {
                two = bytes[bytes.length - 2];
            }

            if (two == 13 && one == 10) {
                eol = new byte[2];
                eol[0] = two;
                eol[1] = one;
            } else if (one == 13 || one == 10) {
                eol = new byte[1];
                eol[0] = one;
            }
        }

        return eol;
    }

    /**
     * Trim bytes.
     * <p>Trim given number of bytes from given byte array.
     *
     * @param bytes Byte array.
     * @param count Integer.
     * @return Byte array.
     */
    public byte[] trimBytes(byte[] bytes, int count) {
        byte[] rest = new byte[bytes.length - count];
        System.arraycopy(bytes, 0, rest, 0, bytes.length - count);
        return rest;
    }

    /**
     * Write string to a socket via the instance DataOutputStream.
     *
     * @param string String to write to socket.
     * @throws IOException Unable to communicate.
     */
    public void write(String string) throws IOException {
        write((string + "\r\n").getBytes(UTF_8));
    }

    /**
     * Write bytes to a socket via the instance DataOutputStream.
     *
     * @param bytes String to write to socket.
     * @throws IOException Unable to communicate.
     */
    public void write(byte[] bytes) throws IOException {
        write(bytes, false);
    }

    /**
     * Write an AUTH payload line to a socket, logging it masked.
     *
     * @param string String to write to socket.
     * @throws IOException Unable to communicate.
     */
    public void writeSecret(String string) throws IOException {
        write((string + "\r\n").getBytes(UTF_8), true);
    }

    /**
     * Write bytes to a socket via the instance DataOutputStream.
     * <p>Every write goes through here; subclasses override it to keep track of what was written.
     *
     * @param bytes  Bytes to write to socket.
     * @param secret True to log the bytes entirely masked.
     * @throws IOException Unable to communicate.
     */
    @SuppressWarnings("java:S2629") // Info should always be enabled.
    protected void write(byte[] bytes, boolean secret) throws IOException {
        ScheduledFuture<?> watchdog = null;
        try {
            watchdog = watchWrite();
            out.write(bytes);
            out.flush();
            log.info(LOG_WRITE, secret ? MASK : mask(new String(bytes).trim()));
        } catch (IOException e) {
            log.info("Error writing: {}", e.getMessage());
            throw e;
        } finally {
            cancel(watchdog);
        }
    }

    /**
     * Closes the connection if the peer does not take the command or reply about to be written
     * within the socket timeout, as a write has no timeout and waits on a peer that reads nothing.
     *
     * @return Future to cancel once the write ends, null if the socket has no timeout.
     * @throws IOException Unable to read the socket timeout.
     */
    private ScheduledFuture<?> watchWrite() throws IOException {
        int timeout = socket != null && !socket.isClosed() ? socket.getSoTimeout() : 0;
        return timeout > 0 ? closeAt(System.currentTimeMillis() + timeout,
                () -> "Peer did not take a write within " + timeout + " ms, closing its connection") : null;
    }

    /**
     * Write to a socket via the instance DataOutputStream.
     * <p>Used for BDAT deliveries.
     *
     * @param bytes      String to write to socket.
     * @param chunkWrite True to chunk string into multiple uneven writes.
     * @param slowBytes  Size of bytes.
     * @param slowWait   Time out miliseconds.
     * @throws IOException Unable to communicate.
     */
    @SuppressWarnings("java:S3776")
    public void write(byte[] bytes, boolean chunkWrite, int slowBytes, int slowWait) throws IOException {
        ContentOutputStream content = new ContentOutputStream(out);
        OutputStream outStream = slowBytes >= 1 && slowWait >= 100 ? new SlowOutputStream(content, slowBytes, slowWait) : content;

        ScheduledFuture<?> watchdog = null;
        try {
            watchdog = watchContent(content);
            int totalBytes = bytes.length;

            // Chunk payload into multiple uneven length writes.
            if (chunkWrite && totalBytes >= 2048) {
                // Calculate chunks between min and max.
                int min = 1024;
                int max = 2048;

                List<Integer> chunks = new ArrayList<>();
                int random;
                do {
                    random = min + Random.no(max - min);
                    totalBytes -= random;
                    chunks.add(random);
                } while (totalBytes > max);
                chunks.add(totalBytes);

                // Write chunks to socket and log.
                int from = 0;
                int to;
                byte[] write;
                for (Integer chunk : chunks) {
                    to = from + chunk;
                    write = Arrays.copyOfRange(bytes, from, to);
                    from = to;
                    outStream.write(write);

                    if (logData && log.isTraceEnabled()) {
                        log.trace(LOG_WRITE, StringUtils.stripEnd(new String(write, UTF_8), null));
                    }
                }
            } else {
                outStream.write(bytes);

                if (logData && log.isTraceEnabled()) {
                    log.trace(LOG_WRITE, StringUtils.stripEnd(new String(bytes, UTF_8), null));
                }
            }
            outStream.flush();
        } catch (IOException e) {
            log.info("Error writing: {}", e.getMessage());
            throw e;
        } finally {
            cancel(watchdog);
        }
    }

    /**
     * Closes the connection if the peer stops taking message content for the socket timeout, as a write
     * has no timeout. Only a write that waits counts, however long the whole message takes.
     *
     * @param content Stream the content is written to.
     * @return Future to cancel once the content is written, null if the socket has no timeout.
     * @throws IOException Unable to read the socket timeout.
     */
    private ScheduledFuture<?> watchContent(ContentOutputStream content) throws IOException {
        int timeout = socket != null && !socket.isClosed() ? socket.getSoTimeout() : 0;
        return timeout > 0 ? closeFrom(System.currentTimeMillis() + timeout, () -> content.isStalled(timeout),
                () -> "Peer did not take message content within " + timeout + " ms, closing its connection") : null;
    }

    /**
     * Writes message content in pieces, keeping since when the one being written waits for the peer.
     */
    private static final class ContentOutputStream extends FilterOutputStream {
        private static final int PIECE = 8192;
        private volatile long waitingSince;

        private ContentOutputStream(OutputStream out) {
            super(out);
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            for (int written = 0; written < length; written += PIECE) {
                waitingSince = System.nanoTime() | 1; // Never 0, which is for no write.
                try {
                    out.write(bytes, offset + written, Math.min(PIECE, length - written));
                } finally {
                    waitingSince = 0;
                }
            }
        }

        private boolean isStalled(long millis) {
            long since = waitingSince;
            return since != 0 && System.nanoTime() - since >= TimeUnit.MILLISECONDS.toNanos(millis);
        }
    }

    /**
     * Write from given InputStream.
     * <p>Used for DATA deliveries.
     * <p>Implements dot stuffing.
     *
     * @param inputStream Input stream.
     * @throws IOException Unable to communicate.
     * @see <a href="https://tools.ietf.org/html/rfc5321#section-4.5.2">RFC 5321 #4.5.2</a>
     */
    public void stream(LineInputStream inputStream) throws IOException {
        stream(inputStream, 1, 0);
    }

    /**
     * Write from given InputStream.
     * <p>Implements slow delivery.
     *
     * @param inputStream Input stream.
     * @param slowBytes   Size of bytes.
     * @param slowWait    Time out miliseconds.
     * @throws IOException Unable to communicate.
     */
    public void stream(LineInputStream inputStream, int slowBytes, int slowWait) throws IOException {
        ContentOutputStream content = new ContentOutputStream(out);
        OutputStream outStream = slowBytes >= 1 && slowWait >= 100
                ? new SlowOutputStream(content, slowBytes, slowWait) : new BufferedOutputStream(content);

        ScheduledFuture<?> watchdog = watchContent(content);
        try {
            byte[] bytes;
            boolean lineStart = true;
            boolean bareCr = false;
            while ((bytes = inputStream.readLine()) != null) {
                // Dot stuffing (RFC 5321 4.5.2), only at a line start: a bare CR does not end a line.
                // A lone dot after a bare CR is stuffed as well: a server that ends lines at a bare CR
                // would take it as the end of the message and read what follows it as commands.
                if (bytes.length > 0 && bytes[0] == '.' && (lineStart || bareCr && isLoneDot(bytes))) {
                    outStream.write('.');
                }
                lineStart = bytes.length > 0 && bytes[bytes.length - 1] == '\n';
                bareCr = bytes.length > 0 && bytes[bytes.length - 1] == '\r';

                outStream.write(bytes);

                if (logData && log.isTraceEnabled()) {
                    log.trace(LOG_WRITE, StringUtils.stripEnd(new String(bytes, UTF_8), null));
                }
            }
            outStream.write("\r\n".getBytes(UTF_8));
            outStream.flush();
        } finally {
            cancel(watchdog);
        }
    }

    /**
     * Is a line a dot followed only by its line ending, if any.
     *
     * @param line Line starting with a dot.
     * @return Boolean.
     */
    private static boolean isLoneDot(byte[] line) {
        for (int i = 1; i < line.length; i++) {
            if (line[i] != '\r' && line[i] != '\n') {
                return false;
            }
        }
        return true;
    }

    /**
     * Enable encryption for the given socket.
     * <p>If a security policy is set in the session, it will be enforced during TLS negotiation.
     * <br>DANE policies require certificate validation against TLSA records.
     * <br>MTA-STS policies require standard PKI validation.
     *
     * @param client True if in client mode.
     * @throws SmtpException SMTP delivery exception.
     */
    public void startTLS(boolean client) throws SmtpException {
        // The handshake reads the socket past the line reader, so the read deadline is kept by closing it.
        long deadline = inc != null ? inc.getDeadline() : 0;
        ScheduledFuture<?> watchdog = deadline > 0
                ? closeAt(deadline, () -> "TLS handshake reached its read deadline, closing its connection") : null;
        try {
            Socket plain = socket;
            socket = Factories.getTLSSocket()
                    .setSocket(socket)
                    .setProtocols(protocols)
                    .setCiphers(ciphers)
                    .setSecurityPolicy(getSecurityPolicy())
                    .startTLS(client);
            transport = plain;
        } catch (Exception e) {
            log.info("Error in {} TLS negociation: {}", (client ? "client" : "server"), e.getMessage());
            close();
            throw new SmtpException(e.getMessage());
        } finally {
            cancel(watchdog);
        }
    }

    /**
     * Closes the connection once the read about to start waits on the peer past its deadline or,
     * while the server is under stress, the stress timeout of a line. A read checks both only when
     * it returns, and one waiting for a peer that sends nothing, or for the rest of a TLS record
     * that is sent a byte at a time, does not return.
     *
     * @param lines True for a read of lines, which the stress timeout applies to.
     * @return Future to cancel once the read ends, null if it has neither.
     */
    private ScheduledFuture<?> watchRead(boolean lines) {
        long deadline = inc != null ? inc.getDeadline() : 0;
        long stressTimeout = lines && inc != null ? inc.getStressTimeout() : 0;
        if (deadline <= 0 && stressTimeout <= 0) {
            return null;
        }
        long now = System.currentTimeMillis();
        long first = Math.min(deadline > 0 ? deadline : Long.MAX_VALUE, stressTimeout > 0 ? now + stressTimeout : Long.MAX_VALUE);
        return closeFrom(first + OVERDUE_GRACE, () -> inc.isOverdue(lines, OVERDUE_GRACE),
                () -> "Read reached its deadline or stress timeout, closing its connection");
    }

    /**
     * Cancels a deadline once its work ended.
     *
     * @param watchdog Future from {@link #closeAt(long, Supplier)}, or null for none.
     */
    private static void cancel(ScheduledFuture<?> watchdog) {
        if (watchdog != null) {
            watchdog.cancel(false);
        }
    }

    /**
     * Closes the connection at the deadline, and again each second until the returned future is
     * cancelled, as a socket read or write does not end otherwise: a peer sending a byte at a time
     * renews each read's timeout, and writes have none. Each close runs on a thread of its own, as
     * closing a TLS socket another thread writes to waits on that write, which ends only once the
     * socket under it is closed.
     *
     * @param deadline Deadline in epoch milliseconds.
     * @param reason   Logged when the connection is closed.
     * @return Future to cancel once the work ends.
     */
    public ScheduledFuture<?> closeAt(long deadline, Supplier<String> reason) {
        return closeFrom(deadline, () -> true, reason);
    }

    /**
     * Closes the connection as {@link #closeAt(long, Supplier)} does, each time only if it is due.
     *
     * @param from   Time of the first check in epoch milliseconds.
     * @param due    Tells if the connection is to be closed.
     * @param reason Logged when the connection is closed.
     * @return Future to cancel once the work ends.
     */
    private ScheduledFuture<?> closeFrom(long from, BooleanSupplier due, Supplier<String> reason) {
        AtomicBoolean closing = new AtomicBoolean();
        return DEADLINES.scheduleWithFixedDelay(() -> {
            if (due.getAsBoolean() && closing.compareAndSet(false, true)) {
                // This thread has none of the log context that names the session and its peer.
                log.warn("{} (peer={} session={})", reason.get(),
                        socket != null ? socket.getRemoteSocketAddress() : null, getUid());
                Thread.ofVirtual().start(() -> {
                    try {
                        closeTransport();
                        close();
                    } finally {
                        closing.set(false);
                    }
                });
            }
        }, Math.max(0, from - System.currentTimeMillis()), 1000, TimeUnit.MILLISECONDS);
    }

    /**
     * Closes the socket under the TLS one, if any, which ends a write the TLS socket waits on.
     */
    private void closeTransport() {
        try {
            if (transport != null) {
                transport.close();
            }
        } catch (IOException e) {
            log.info("Socket already closed.");
        }
    }

    /**
     * Gets the session UID that replies carry (if this is a Connection).
     * <p>Default implementation returns an empty string. Connection overrides this.
     *
     * @return Session UID.
     */
    protected String getUid() {
        return "";
    }

    /**
     * Gets security policy from session (if this is a Connection).
     * <p>Default implementation returns null. Connection overrides this.
     *
     * @return SecurityPolicy or null.
     */
    protected SecurityPolicy getSecurityPolicy() {
        return null;
    }

    /**
     * Close socket.
     */
    public void close() {
        try {
            if (socket != null && !socket.isClosed()) {
                socket.close();
                log.info("Socket closed.");
            }
        } catch (IOException e) {
            log.info("Socket already closed.");
        }
    }

    /**
     * Replies to input that cannot be read on safely and closes the connection.
     * <p>Output is shut down and input still arriving is read and dropped for a bounded time
     * first, so closing does not reset the connection before the client reads the reply.
     *
     * @param response SMTP reply string.
     * @throws IOException Unable to write the reply.
     */
    public void refuseAndClose(String response) throws IOException {
        refused = true;
        try {
            write(response);
        } finally {
            drainAndClose();
        }
    }

    /**
     * Closes the connection as {@link #refuseAndClose(String)} does, after a reply already written.
     */
    public void closeRefused() {
        refused = true;
        drainAndClose();
    }

    /**
     * Shuts down output, then reads and drops input until the client closes, for up to
     * {@link #DRAIN_TIMEOUT} milliseconds and {@link #DRAIN_LIMIT} bytes, and closes the socket.
     */
    private void drainAndClose() {
        if (socket != null && !socket.isClosed() && inc != null) {
            ScheduledFuture<?> watchdog = null;
            try {
                if (!(socket instanceof SSLSocket)) {
                    socket.shutdownOutput();
                }
                socket.setSoTimeout(DRAIN_TIMEOUT);
                inc.setDeadline(System.currentTimeMillis() + DRAIN_TIMEOUT);
                watchdog = watchRead(false);
                byte[] buffer = new byte[8192];
                long drained = 0;
                int read;
                while (drained < DRAIN_LIMIT && (read = inc.read(buffer, 0, buffer.length)) != -1) {
                    drained += read;
                }
            } catch (IOException e) {
                log.debug("Stopped draining input: {}", e.getMessage());
            } finally {
                cancel(watchdog);
            }
        }
        close();
    }

    /**
     * Checks if the connection was closed by {@link #refuseAndClose(String)}.
     *
     * @return True if refused and closed.
     */
    public boolean isRefused() {
        return refused;
    }

    /**
     * Checks if the socket is connected and not closed.
     *
     * @return True if socket is connected and open, false otherwise.
     */
    public boolean isConnected() {
        return socket != null && socket.isConnected() && !socket.isClosed();
    }

    /**
     * Checks if the socket was closed on this side.
     *
     * @return True if socket was closed, false otherwise.
     */
    public boolean isClosed() {
        return socket != null && socket.isClosed();
    }
}
