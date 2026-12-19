package com.mimecast.robin.smtp.connection;

import com.mimecast.robin.main.Factories;
import com.mimecast.robin.mime.HeaderFraming;
import com.mimecast.robin.smtp.SmtpResponses;
import com.mimecast.robin.smtp.io.LineInputStream;
import com.mimecast.robin.smtp.io.SlowOutputStream;
import com.mimecast.robin.smtp.security.SecurityPolicy;
import com.mimecast.robin.util.Random;
import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import javax.naming.LimitExceededException;
import javax.net.ssl.SSLSocket;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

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
     * Socket instance.
     */
    Socket socket;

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
     * Constants.
     */
    private static final Charset UTF_8 = StandardCharsets.UTF_8;
    private static final int DASH = 45;
    private static final String LOG_WRITE = ">> {}";
    private static final byte[] CRLF = {'\r', '\n'};
    private static final byte[] DOT_CRLF = {'.', '\r', '\n'};

    /**
     * @param timeout Time in milliseconds.
     * @throws IOException Unable to communicate.
     */
    public void setTimeout(int timeout) throws IOException {
        if (socket != null) {
            socket.setSoTimeout(timeout);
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

        try {
            byte[] read;
            while ((read = inc.readLine()) != null) {
                // Decode the line once instead of three times.
                String line = new String(read, UTF_8);
                log.info("<< {}", StringUtils.stripEnd(line, null));

                if (expectedCode.length() == 3) {
                    receivedCode = line.trim().substring(0, expectedCode.length());
                }
                received.append(line);

                if (isSmtpStop(read)) {
                    break;
                }
            }
        } catch (IOException e) {
            log.info("Error reading: {}", e.getMessage());
            throw e;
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
        while (remaining > 0) {
            int read = inc.read(buffer, 0, Math.min(buffer.length, remaining));
            if (read == -1) {
                throw new EOFException("Unexpected end of stream with " + remaining + " bytes left to read");
            }
            outputStream.write(buffer, 0, read);
            remaining -= read;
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
        try {
            byte[] read;
            byte[] eol = new byte[0];
            int totalLength = 0;
            while ((read = inc.readLine()) != null) {
                totalLength += read.length;

                if (totalLength > emailSizeLimit) {
                    throw new LimitExceededException("Email size limit exceeded.");
                }

                // Only <CRLF>.<CRLF> ends DATA (RFC 5321 4.1.1.4); the CRLF of the DATA command precedes the first line.
                // Lenient servers also end DATA on a lone dot next to a bare CR or LF, so such a line
                // is refused: passed on, it would let a second message be smuggled past them.
                if (isDotLine(read)) {
                    if (Arrays.equals(eol.length == 0 ? CRLF : eol, CRLF) && Arrays.equals(read, DOT_CRLF)) {
                        if (framing != null) framing.finish();
                        return;
                    }
                    throw new SmtpProtocolException(SmtpResponses.BARE_LINE_ENDING_DOT_554);
                }

                // Dot unstuffing (RFC 5321 4.5.2), only at a line start: a bare CR does not end a line.
                boolean lineStart = eol.length == 0 || eol[eol.length - 1] == '\n';
                int offset = lineStart && read.length > 0 && read[0] == '.' ? 1 : 0;

                if (framing != null) framing.accept(read, offset, read.length - offset);

                // Write previous EOL if any
                out.write(eol);
                // Get current EOL and store.
                eol = getEol(read);

                // Write line without EOL, avoiding a per-line array copy.
                out.write(read, offset, read.length - eol.length - offset);
            }
            // A message cut short must not be accepted as complete.
            throw new EOFException("Connection closed before end of DATA");
        } catch (IOException e) {
            log.info("Error reading: {}", e.getMessage());
            throw e;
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
    @SuppressWarnings("java:S2629") // Info should always be enabled.
    public void write(byte[] bytes) throws IOException {
        try {
            out.write(bytes);
            out.flush();
            log.info(LOG_WRITE, new String(bytes).trim());
        } catch (IOException e) {
            log.info("Error writing: {}", e.getMessage());
            throw e;
        }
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
        OutputStream outStream = slowBytes >= 1 && slowWait >= 100 ? new SlowOutputStream(out, slowBytes, slowWait) : out;

        try {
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
        OutputStream outStream = slowBytes >= 1 && slowWait >= 100
                ? new SlowOutputStream(out, slowBytes, slowWait) : new BufferedOutputStream(out);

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
        try {
            socket = Factories.getTLSSocket()
                    .setSocket(socket)
                    .setProtocols(protocols)
                    .setCiphers(ciphers)
                    .setSecurityPolicy(getSecurityPolicy())
                    .startTLS(client);
        } catch (Exception e) {
            log.info("Error in {} TLS negociation: {}", (client ? "client" : "server"), e.getMessage());
            close();
            throw new SmtpException(e.getMessage());
        }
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
