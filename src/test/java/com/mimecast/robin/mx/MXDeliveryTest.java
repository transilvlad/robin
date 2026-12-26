package com.mimecast.robin.mx;

import com.mimecast.robin.config.BasicConfig;
import com.mimecast.robin.mx.assets.SimpleDnsRecord;
import com.mimecast.robin.smtp.EmailDelivery;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.security.SecureMxRecord;
import com.mimecast.robin.smtp.security.SecurityPolicy;
import com.mimecast.robin.smtp.session.Session;
import com.mimecast.robin.smtp.transaction.EnvelopeTransactionList;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class MXDeliveryTest {
    @Test
    void dnsOutageKeepsDurableDomainAndReportsRetryableFailure() {
        assertRoutingFailure(false, "451");
    }

    @Test
    void nullMxOrNxdomainReportsPermanentFailure() {
        assertRoutingFailure(true, "550");
    }

    private void assertRoutingFailure(boolean permanent, String code) {
        Session queued = queued();
        MXResolver resolver = new MXResolver() {
            @Override
            public List<SecureMxRecord> resolveDeliveryMx(String domain) {
                throw new MailRoutingException("synthetic DNS failure", permanent);
            }
        };
        new MXDelivery(resolver, attempt -> fail("Must not deliver after DNS failure")).deliver(queued);
        assertEquals(code, queued.getSessionTransactionList().getErrors().getFirst().getResponseCode());
        assertEquals(List.of("destination.invalid"), queued.getMx());
        assertEquals(1, queued.getEnvelopes().size());
    }

    @Test
    void deliveryUsesFreshTransportPerMxAndDoesNotFailOverAfterMail() {
        AtomicInteger attempts = new AtomicInteger();
        MXResolver resolver = new MXResolver() {
            @Override
            public List<SecureMxRecord> resolveDeliveryMx(String domain) {
                return List.of(
                        new SecureMxRecord(new SimpleDnsRecord("192.0.2.1", 10), SecurityPolicy.mtaSts("mx1.test", "enforce")),
                        new SecureMxRecord(new SimpleDnsRecord("192.0.2.2", 20), SecurityPolicy.opportunistic("mx2.test")));
            }
        };
        Runnable replied = () -> {};
        long deadline = System.currentTimeMillis() + 3_600_000L;
        Session queued = queued().setAuth(true).setPassword("untrusted").setStartTls(true).setReplyListener(replied)
                .setDeadlineEpochMillis(deadline);
        new MXDelivery(resolver, attempt -> {
            attempts.incrementAndGet();
            assertEquals(deadline, attempt.getDeadlineEpochMillis(), "Each MX tried ends by the delivery's deadline");
            assertSame(replied, attempt.getReplyListener(), "The queue hears when the MX replies");
            assertEquals("192.0.2.1", queued.getFriendAddr(), "The queue hears which MX replies");
            assertFalse(attempt.isAuth());
            assertFalse(attempt.isStartTls());
            assertEquals("", attempt.getPassword());
            assertTrue(attempt.isTls());
            assertEquals("mx1.test", attempt.getSecurityPolicy().getMxHostname());
            EnvelopeTransactionList envelope = new EnvelopeTransactionList();
            envelope.addTransaction("MAIL", "250 OK");
            attempt.getSessionTransactionList().addEnvelope(envelope);
        }).deliver(queued);
        assertEquals(1, attempts.get());
        assertEquals(1, queued.getSessionTransactionList().getEnvelopes().size());
        assertEquals(List.of("destination.invalid"), queued.getMx());
    }

    @Test
    void aHostThatRefusesTheTlsItsPolicyRequiresIsPassedOverForTheNextOne() throws Exception {
        List<String> commands = new CopyOnWriteArrayList<>();
        try (ServerSocket listener = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> refuseStartTls(listener, commands));
            MXResolver resolver = new MXResolver() {
                @Override
                public List<SecureMxRecord> resolveDeliveryMx(String domain) {
                    return List.of(
                            new SecureMxRecord(new SimpleDnsRecord("mx1.test", 10), SecurityPolicy.mtaSts("mx1.test", "enforce")),
                            new SecureMxRecord(new SimpleDnsRecord("mx2.test", 20), SecurityPolicy.mtaSts("mx2.test", "enforce")));
                }
            };
            List<String> tried = new ArrayList<>();
            Session queued = queued();

            new MXDelivery(resolver, mx -> List.of("127.0.0.1"), attempt -> {
                tried.add(attempt.getSecurityPolicy().getMxHostname());
                new EmailDelivery(attempt.setPort(listener.getLocalPort())).send();
            }).deliver(queued);

            assertEquals(List.of("mx1.test", "mx2.test"), tried);
            assertTrue(commands.stream().noneMatch(command -> command.startsWith("MAIL")), commands.toString());
            var errors = queued.getSessionTransactionList().getErrors();
            assertEquals(1, errors.size());
            assertEquals("451 4.7.4 Security policy MTA_STS requires TLS for mx2.test but STARTTLS was refused: "
                    + "502 5.5.1 Unrecognized command", errors.getFirst().getResponse());
        }
    }

    @Test
    void aHostThatRefusesBeforeMailIsPassedOverForTheNextOne() throws Exception {
        List<String> commands = new CopyOnWriteArrayList<>();
        try (ServerSocket listener = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> refuseStartTls(listener, commands));
            MXResolver resolver = new MXResolver() {
                @Override
                public List<SecureMxRecord> resolveDeliveryMx(String domain) {
                    return List.of(
                            new SecureMxRecord(new SimpleDnsRecord("greeting.test", 10), SecurityPolicy.opportunistic("greeting.test")),
                            new SecureMxRecord(new SimpleDnsRecord("starttls.test", 20), SecurityPolicy.opportunistic("starttls.test")),
                            new SecureMxRecord(new SimpleDnsRecord("mail.test", 30), SecurityPolicy.opportunistic("mail.test")),
                            new SecureMxRecord(new SimpleDnsRecord("last.test", 40), SecurityPolicy.opportunistic("last.test")));
                }
            };
            List<String> tried = new ArrayList<>();
            Session queued = queued();

            new MXDelivery(resolver, mx -> List.of("127.0.0.1"), attempt -> {
                String host = attempt.getSecurityPolicy().getMxHostname();
                tried.add(host);
                switch (host) {
                    case "greeting.test" -> attempt.getSessionTransactionList().addTransaction("SMTP", "554 5.7.1 No", true);
                    case "starttls.test" -> new EmailDelivery(attempt.setPort(listener.getLocalPort())).send();
                    default -> {
                        EnvelopeTransactionList envelope = new EnvelopeTransactionList();
                        envelope.addTransaction("MAIL", "550 5.7.1 Sender refused", true);
                        attempt.getSessionTransactionList().addEnvelope(envelope);
                    }
                }
            }).deliver(queued);

            assertEquals(List.of("greeting.test", "starttls.test", "mail.test"), tried, "A refusal of MAIL is final");
            assertTrue(commands.contains("STARTTLS"), commands.toString());
            assertTrue(commands.stream().noneMatch(command -> command.startsWith("MAIL")), commands.toString());
            assertEquals(List.of(), queued.getSessionTransactionList().getErrors());
            assertEquals(1, queued.getSessionTransactionList().getEnvelopes().size());
        }
    }

    private static void refuseStartTls(ServerSocket listener, List<String> commands) {
        while (!listener.isClosed()) {
            try (Socket socket = listener.accept();
                 BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
                String reply = "220 mx.test ESMTP";
                do {
                    socket.getOutputStream().write((reply + "\r\n").getBytes(StandardCharsets.UTF_8));
                    String command = in.readLine();
                    if (command == null) {
                        break;
                    }
                    commands.add(command);
                    reply = command.startsWith("EHLO") ? "250-mx.test\r\n250 STARTTLS"
                            : command.equals("STARTTLS") ? "502 5.5.1 Unrecognized command" : "250 2.0.0 OK";
                } while (true);
            } catch (IOException e) {
                // Closed, or the client left.
            }
        }
    }

    @Test
    void hostsPastTheCandidateLimitAreNotResolved() {
        List<SecureMxRecord> records = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            records.add(new SecureMxRecord(new SimpleDnsRecord("mx" + i + ".test", 10 + i),
                    SecurityPolicy.opportunistic("mx" + i + ".test")));
        }
        MXResolver resolver = new MXResolver() {
            @Override
            public List<SecureMxRecord> resolveDeliveryMx(String domain) {
                return records;
            }
        };
        List<String> resolved = new ArrayList<>();
        AtomicInteger attempts = new AtomicInteger();
        new MXDelivery(resolver, mx -> {
            resolved.add(mx.getHostname());
            return List.of("192.0.2.1", "192.0.2.2", "192.0.2.3");
        }, attempt -> attempts.incrementAndGet()).deliver(queued());
        assertEquals(16, attempts.get(), "maxMxCandidates addresses are tried");
        assertEquals(6, resolved.size(), "Hosts past the limit are not resolved");

        resolved.clear();
        new MXDelivery(resolver, mx -> {
            resolved.add(mx.getHostname());
            return List.of();
        }, attempt -> fail("No address to try")).deliver(queued());
        assertEquals(16, resolved.size(), "Nor are more hosts than the limit, though none has an address");
    }

    @Test
    void noFurtherMxIsResolvedOrTriedOnceTheDeliveryDeadlinePassed() {
        List<SecureMxRecord> records = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            records.add(new SecureMxRecord(new SimpleDnsRecord("mx" + i + ".test", 10 + i),
                    SecurityPolicy.opportunistic("mx" + i + ".test")));
        }
        MXResolver resolver = new MXResolver() {
            @Override
            public List<SecureMxRecord> resolveDeliveryMx(String domain) {
                return records;
            }
        };
        List<String> resolved = new ArrayList<>();
        AtomicInteger attempts = new AtomicInteger();
        Session queued = queued().setDeadlineEpochMillis(System.currentTimeMillis() + 60_000);
        new MXDelivery(resolver, mx -> {
            resolved.add(mx.getHostname());
            return List.of("192.0.2.1", "192.0.2.2");
        }, attempt -> {
            attempts.incrementAndGet();
            // The first attempt runs until the deadline, which closes its connection.
            queued.setDeadlineEpochMillis(System.currentTimeMillis() - 1);
            attempt.getSessionTransactionList().addTransaction("SMTP", EmailDelivery.DEADLINE_ERROR, true);
        }).deliver(queued);
        assertEquals(1, attempts.get());
        assertEquals(List.of("mx0.test"), resolved);
        assertEquals(EmailDelivery.DEADLINE_ERROR, queued.getSessionTransactionList().getErrors().getLast().getResponse());
    }

    @Test
    void aNegativeCandidateLimitTriesNoAddress() {
        assertEquals(16, MXDelivery.candidateLimit(new BasicConfig(new HashMap<>())));
        assertEquals(0, MXDelivery.candidateLimit(new BasicConfig(new HashMap<>(Map.of("maxMxCandidates", -1)))));
        assertEquals(3, MXDelivery.candidateLimit(new BasicConfig(new HashMap<>(Map.of("maxMxCandidates", 3)))));
    }

    @Test
    void mtaStsTestingIsNotMandatoryTls() {
        assertFalse(SecurityPolicy.mtaSts("mx.test", "testing").isTlsMandatory());
        assertFalse(SecurityPolicy.mtaSts("mx.test", "none").isTlsMandatory());
        assertTrue(SecurityPolicy.mtaSts("mx.test", "enforce").isTlsMandatory());
    }

    private Session queued() {
        return new Session().setMx(List.of("destination.invalid")).addEnvelope(
                new MessageEnvelope().setMail("sender@example.test").setRcpt("recipient@destination.invalid"));
    }
}
