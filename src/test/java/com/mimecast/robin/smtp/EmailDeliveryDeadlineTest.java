package com.mimecast.robin.smtp;

import com.mimecast.robin.main.Foundation;
import com.mimecast.robin.smtp.session.Session;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.naming.ConfigurationException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A delivery ends at its session's deadline, however its server holds it.
 */
class EmailDeliveryDeadlineTest {

    @BeforeAll
    static void before() throws ConfigurationException {
        Foundation.init("src/test/resources/cfg/");
    }

    @Test
    void aServerAnsweringAByteAtATimeIsCutOffAtTheDeadline() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread tarpit = Thread.ofVirtual().start(() -> {
                try (Socket client = server.accept(); OutputStream out = client.getOutputStream()) {
                    // Each byte renews the read timeout, and the greeting never ends.
                    for (int i = 0; i < 100; i++) {
                        out.write('2');
                        out.flush();
                        Thread.sleep(200);
                    }
                } catch (Exception e) {
                    // The client closed the connection.
                }
            });
            Session session = session(server.getLocalPort())
                    .setDeadlineEpochMillis(System.currentTimeMillis() + 1500);

            long started = System.currentTimeMillis();
            new EmailDelivery(session).send();
            long took = System.currentTimeMillis() - started;

            assertTrue(took < 10_000, "Ended at its deadline, not after " + took + " ms");
            assertEquals(EmailDelivery.DEADLINE_ERROR,
                    session.getSessionTransactionList().getErrors().getLast().getResponse());
            tarpit.interrupt();
        }
    }

    @Test
    void aDeliveryPastItsDeadlineDoesNotConnect() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            server.setSoTimeout(500);
            AtomicInteger accepted = new AtomicInteger();
            Session session = session(server.getLocalPort()).setDeadlineEpochMillis(System.currentTimeMillis() - 1);

            new EmailDelivery(session).send();

            try (Socket ignored = server.accept()) {
                accepted.incrementAndGet();
            } catch (SocketTimeoutException e) {
                // Nothing connected.
            }
            assertEquals(0, accepted.get());
            assertEquals(EmailDelivery.DEADLINE_ERROR,
                    session.getSessionTransactionList().getErrors().getLast().getResponse());
        }
    }

    private static Session session(int port) {
        Session session = new Session().setMx(List.of(InetAddress.getLoopbackAddress().getHostAddress()))
                .setPort(port).setEhlo("example.com").setTimeout(60_000);
        MessageEnvelope envelope = new MessageEnvelope();
        envelope.setMail("tony@example.com");
        envelope.setRcpt("pepper@example.com");
        envelope.setMessage("Rescue me!");
        session.addEnvelope(envelope);
        return session;
    }
}
