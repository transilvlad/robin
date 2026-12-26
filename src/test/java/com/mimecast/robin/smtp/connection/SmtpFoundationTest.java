package com.mimecast.robin.smtp.connection;

import com.mimecast.robin.main.Foundation;
import com.mimecast.robin.smtp.SmtpResponses;
import com.mimecast.robin.smtp.io.LineInputStream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.naming.ConfigurationException;
import javax.naming.LimitExceededException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ScheduledFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SmtpFoundationTest {

    @BeforeAll
    static void before() throws ConfigurationException {
        Foundation.init("src/test/resources/cfg/");
    }

    @Test
    void readCommandDoesNotJoinContinuationLines() throws Exception {
        ConnectionMock connection = new ConnectionMock(new StringBuilder("MAIL-FROM:<a@example.com>\r\nQUIT\r\n"));

        assertEquals("MAIL-FROM:<a@example.com>\r\n", connection.readCommand());
        assertEquals("QUIT\r\n", connection.readCommand());
        assertEquals("", connection.readCommand());
    }

    @Test
    void readCommandRefusesALineOverTheLimit() throws Exception {
        String atLimit = "A".repeat(SmtpFoundation.COMMAND_LINE_LIMIT - 2) + "\r\n";
        ConnectionMock connection = new ConnectionMock(new StringBuilder(atLimit
                + "B".repeat(SmtpFoundation.COMMAND_LINE_LIMIT * 10)));

        assertEquals(atLimit, connection.readCommand());
        SmtpProtocolException e = assertThrows(SmtpProtocolException.class, connection::readCommand);
        assertEquals(SmtpResponses.LINE_TOO_LONG_500, e.getResponse());
    }

    @Test
    void readCommandLogsAuthCredentialsMasked() throws Exception {
        ConnectionMock connection = new ConnectionMock(new StringBuilder(
                "AUTH PLAIN AHRvbnkAc3Rhcms=\r\nauth login dG9ueQ== \r\nc3Rhcms=\r\nAUTH LOGIN\r\n"));

        try (LogCapture capture = new LogCapture(SmtpFoundation.class)) {
            assertEquals("AUTH PLAIN AHRvbnkAc3Rhcms=\r\n", connection.readCommand());
            assertEquals("auth login dG9ueQ== \r\n", connection.readCommand());
            assertEquals("c3Rhcms=\r\n", connection.readCommand(true));
            assertEquals("AUTH LOGIN\r\n", connection.readCommand());

            String log = capture.getLog();
            assertTrue(log.contains("<< AUTH PLAIN ****"), log);
            assertTrue(log.contains("<< auth login ****"), log);
            assertTrue(log.contains("<< ****"), log);
            assertTrue(log.contains("<< AUTH LOGIN"), log);
            assertFalse(log.contains("AHRvbnkAc3Rhcms="), log);
            assertFalse(log.contains("dG9ueQ=="), log);
            assertFalse(log.contains("c3Rhcms="), log);
        }
    }

    @Test
    void authCredentialsAreMaskedInEveryFormTheServerTakesAsAuth() {
        // The server trims a command and splits it on spaces, colons and equals signs.
        for (String line : List.of(" AUTH PLAIN AHRvbnkAc3Rhcms=\r\n", "\tAUTH PLAIN AHRvbnkAc3Rhcms=\r\n",
                "AUTH PLAIN=AHRvbnkAc3Rhcms=\r\n", "AUTH PLAIN:AHRvbnkAc3Rhcms=\r\n",
                "AUTH=PLAIN AHRvbnkAc3Rhcms=\r\n", "auth:plain AHRvbnkAc3Rhcms=\r\n")) {
            assertFalse(SmtpFoundation.mask(line).contains("AHRvbnk"), line);
            assertTrue(SmtpFoundation.mask(line).contains(SmtpFoundation.MASK), line);
        }
        for (String line : List.of("AUTH LOGIN\r\n", "250-AUTH PLAIN LOGIN\r\n", "250 AUTH=PLAIN LOGIN\r\n",
                "MAIL FROM:<tony@example.com> AUTH=<>\r\n")) {
            assertEquals(line, SmtpFoundation.mask(line));
        }
    }

    @Test
    void writeLogsAuthCredentialsMasked() throws Exception {
        ConnectionMock connection = new ConnectionMock(new StringBuilder());

        try (LogCapture capture = new LogCapture(SmtpFoundation.class)) {
            connection.write("AUTH LOGIN dG9ueQ== c3Rhcms=");
            connection.writeSecret("c3Rhcms=");
            connection.write("MAIL FROM:<tony@example.com>");

            assertEquals("AUTH LOGIN dG9ueQ== c3Rhcms=\r\nc3Rhcms=\r\nMAIL FROM:<tony@example.com>\r\n",
                    connection.getOutput());
            String log = capture.getLog();
            assertTrue(log.contains(">> AUTH LOGIN ****"), log);
            assertTrue(log.contains(">> ****"), log);
            assertTrue(log.contains(">> MAIL FROM:<tony@example.com>"), log);
            assertFalse(log.contains("dG9ueQ=="), log);
            assertFalse(log.contains("c3Rhcms="), log);
        }
    }

    @Test
    void readMultilineRefusesADataLineOverTheLimit() {
        ConnectionMock connection = new ConnectionMock(new StringBuilder("Subject: Long\r\n\r\n"
                + "x".repeat(SmtpFoundation.DATA_LINE_LIMIT) + "\r\n.\r\n"));

        SmtpProtocolException e = assertThrows(SmtpProtocolException.class,
                () -> connection.readMultiline(new ByteArrayOutputStream(), Integer.MAX_VALUE));
        assertEquals(SmtpResponses.LINE_TOO_LONG_554, e.getResponse());
    }

    @Test
    void readRefusesAReplyWithTooManyLines() {
        ConnectionMock connection = new ConnectionMock(new StringBuilder(
                "250-x\r\n".repeat(SmtpFoundation.REPLY_LINES_LIMIT) + "250 x\r\n"));

        assertThrows(IOException.class, () -> connection.read("250"));
    }

    @Test
    void readRefusesAReplyOverTheSizeLimit() {
        ConnectionMock connection = new ConnectionMock(new StringBuilder(
                "250-" + "x".repeat(SmtpFoundation.REPLY_SIZE_LIMIT / 2) + "\r\n"
                        + "250 " + "x".repeat(SmtpFoundation.REPLY_SIZE_LIMIT / 2) + "\r\n"));

        assertThrows(IOException.class, () -> connection.read("250"));
    }

    @Test
    void readRefusesAReplyThatEndsAfterAContinuationLine() {
        ConnectionMock connection = new ConnectionMock(new StringBuilder("250-queued\r\n"));

        assertThrows(IOException.class, () -> connection.read("250"));
    }

    @Test
    void readReturnsNothingWhenTheStreamEndsBeforeAReply() throws Exception {
        assertEquals("", new ConnectionMock(new StringBuilder()).read("250"));
    }

    @Test
    void readJoinsAReplyWithinTheLimits() throws Exception {
        ConnectionMock connection = new ConnectionMock(new StringBuilder(
                "250-x\r\n".repeat(SmtpFoundation.REPLY_LINES_LIMIT - 1) + "250 x\r\n"));

        assertEquals(SmtpFoundation.REPLY_LINES_LIMIT * 7, connection.read("250").length());
    }

    @Test
    void readTakesAReplyShorterThanItsCode() throws Exception {
        ConnectionMock connection = new ConnectionMock(new StringBuilder("25\r\n"));

        assertEquals("25\r\n", connection.read("250"));
    }

    @Test
    void readMultilineTakesAMessageOfExactlyTheSizeLimit() throws Exception {
        // RFC 1870 counts the message as sent less dot stuffing and the terminator.
        String message = "Subject: Size\r\n\r\n.dot\r\nBody\r\n";
        String data = "Subject: Size\r\n\r\n..dot\r\nBody\r\n.\r\n";

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new ConnectionMock(new StringBuilder(data)).readMultiline(out, message.length());
        assertEquals("Subject: Size\r\n\r\n.dot\r\nBody", out.toString(StandardCharsets.UTF_8));

        ConnectionMock over = new ConnectionMock(new StringBuilder(data + "QUIT\r\n"));
        assertThrows(LimitExceededException.class, () -> over.readMultiline(new ByteArrayOutputStream(), message.length() - 1));
        // Refused only once the message is read to its end, so the client reads the reply.
        assertEquals("QUIT\r\n", over.readCommand());
    }

    @Test
    void refuseAndCloseLetsTheClientReadTheReplyWhileItIsStillSending() throws Exception {
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             Socket client = new Socket(listener.getInetAddress(), listener.getLocalPort())) {
            Connection connection = new Connection(listener.accept());

            // The client is still sending its message when the reply is written. Input left unread
            // or arriving after close makes the socket reset the connection, losing the reply.
            byte[] line = ("x".repeat(1000) + "\r\n").getBytes(StandardCharsets.UTF_8);
            OutputStream clientOut = client.getOutputStream();
            for (int i = 0; i < 64; i++) {
                clientOut.write(line);
            }
            Thread sender = Thread.ofVirtual().start(() -> {
                try {
                    for (int i = 0; i < 200; i++) {
                        clientOut.write(line);
                        Thread.sleep(2);
                    }
                    client.shutdownOutput();
                } catch (IOException | InterruptedException e) {
                    // Reset by the server.
                }
            });
            Thread.sleep(100);
            Thread refuser = Thread.ofVirtual().start(() -> {
                try {
                    connection.refuseAndClose(SmtpResponses.BARE_LINE_ENDING_DOT_554);
                } catch (IOException e) {
                    // Asserted by the client below.
                }
            });
            Thread.sleep(300);

            client.setSoTimeout(10000);
            assertEquals(SmtpResponses.BARE_LINE_ENDING_DOT_554 + "\r\n",
                    new String(client.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
            sender.join();
            refuser.join();
            assertTrue(connection.isRefused());
        }
    }

    @Test
    void aWriteThePeerDoesNotTakeIsCutOffAtTheSocketTimeout() throws Exception {
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             Socket client = new Socket()) {
            // Small buffers, so the replies the peer does not read soon fill them.
            client.setReceiveBufferSize(1024);
            client.connect(listener.getLocalSocketAddress());
            try (Socket accepted = listener.accept()) {
                accepted.setSendBufferSize(1024);
                Connection connection = new Connection(accepted);
                connection.setTimeout(1000);
                String reply = "250 " + "x".repeat(8192);

                assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertThrows(IOException.class, () -> {
                    for (int i = 0; i < 10_000; i++) {
                        connection.write(reply);
                    }
                }));
                assertTrue(connection.isClosed());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void contentThePeerStopsTakingIsCutOffAtTheSocketTimeout(boolean bdat) throws Exception {
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             Socket peer = new Socket()) {
            peer.setReceiveBufferSize(1024);
            peer.connect(listener.getLocalSocketAddress());
            try (Socket accepted = listener.accept()) {
                accepted.setSendBufferSize(1024);
                Connection connection = new Connection(accepted);
                connection.setTimeout(1000);

                assertTimeoutPreemptively(Duration.ofSeconds(20), () -> assertThrows(IOException.class,
                        () -> writeContent(connection, "x".repeat(998).concat("\r\n").repeat(32 * 1024).getBytes(StandardCharsets.UTF_8), bdat)));
                assertTrue(connection.isClosed());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void contentAPeerTakesSlowlyIsNotCutOff(boolean bdat) throws Exception {
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             Socket peer = new Socket()) {
            peer.setReceiveBufferSize(16 * 1024);
            peer.connect(listener.getLocalSocketAddress());
            try (Socket accepted = listener.accept()) {
                accepted.setSendBufferSize(16 * 1024);
                Connection connection = new Connection(accepted);
                connection.setTimeout(2000);
                byte[] content = "x".repeat(998).concat("\r\n").repeat(1024).getBytes(StandardCharsets.UTF_8);

                // In all it takes the peer longer than the timeout, though never that long for any part.
                long[] received = {0};
                Thread reader = Thread.ofVirtual().start(() -> {
                    byte[] buffer = new byte[32 * 1024];
                    try {
                        int read;
                        while (received[0] < content.length && (read = peer.getInputStream().readNBytes(buffer, 0, buffer.length)) > 0) {
                            received[0] += read;
                            Thread.sleep(100);
                        }
                    } catch (IOException | InterruptedException e) {
                        // Asserted below.
                    }
                });
                writeContent(connection, content, bdat);
                accepted.shutdownOutput();
                reader.join(20_000);

                assertFalse(connection.isClosed());
                assertTrue(received[0] >= content.length, "Received " + received[0]);
            }
        }
    }

    private static void writeContent(Connection connection, byte[] content, boolean bdat) throws IOException {
        if (bdat) {
            connection.write(content, false, 0, 0);
        } else {
            connection.stream(new LineInputStream(new ByteArrayInputStream(content), 8192));
        }
    }

    @Test
    void aCancelledDeadlineIsNotKeptUntilItsTime() {
        ConnectionMock connection = new ConnectionMock(new StringBuilder());
        ScheduledFuture<?> deadline = connection.closeAt(System.currentTimeMillis() + 3_600_000, () -> "Not reached");
        assertTrue(SmtpFoundation.DEADLINES.getQueue().contains(deadline));

        deadline.cancel(false);

        assertFalse(SmtpFoundation.DEADLINES.getQueue().contains(deadline));
    }

    @Test
    void writeSecretKeepsTheWriteBookkeeping() throws Exception {
        ConnectionMock connection = new ConnectionMock(new StringBuilder());
        connection.writeSecret("235 2.7.0 Authorized");

        assertEquals(235, connection.getLastSmtpStatus());
    }
}
