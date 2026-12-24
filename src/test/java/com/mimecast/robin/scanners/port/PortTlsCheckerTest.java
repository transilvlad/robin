package com.mimecast.robin.scanners.port;

import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for PortTlsChecker hostname matching and PortTlsResult key strength.
 */
class PortTlsCheckerTest {

    @Test
    void portsAreProbedOnTheAddressGivenWithoutLookingUpTheHostName() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 2, InetAddress.getLoopbackAddress())) {
            Thread answer = Thread.ofPlatform().daemon().start(() -> {
                for (int i = 0; i < 2; i++) {
                    try (Socket client = server.accept()) {
                        OutputStream out = client.getOutputStream();
                        out.write("220 probe\r\n".getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                        if (new BufferedReader(new InputStreamReader(client.getInputStream())).readLine() != null) {
                            out.write("250 probe\r\n".getBytes(StandardCharsets.US_ASCII));
                            out.flush();
                        }
                    } catch (Exception e) {
                        return;
                    }
                }
            });
            List<PortTlsResult> results = PortTlsChecker.checkPorts("probe.invalid", InetAddress.getLoopbackAddress(),
                    List.of(server.getLocalPort()), 10, "test.local");
            answer.join(5000);
            assertEquals(1, results.size());
            assertTrue(results.getFirst().isOpen(), String.valueOf(results.getFirst().getErrorMessage()));
        }
    }

    @Test
    void aReplyLineTooLongToBeOneIsNotRead() throws Exception {
        PortTlsResult result = probe(1, (in, out) -> {
            out.write(("220 " + "a".repeat(100_000) + "\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            in.readLine();
        });

        assertNotNull(result);
        assertEquals(PortTlsResult.TlsStatus.ERROR, result.getTlsStatus());
        assertNull(result.getBanner());
    }

    @Test
    void aReplyThatDoesNotEndIsGivenUp() throws Exception {
        long started = System.nanoTime();
        PortTlsResult result = probe(1, (in, out) -> {
            out.write("220 probe\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            in.readLine();
            while (true) {
                out.write("250-EXTENSION\r\n".getBytes(StandardCharsets.US_ASCII));
            }
        });

        assertNotNull(result, "The probe ends with a result, not when it is no longer waited for");
        assertEquals(PortTlsResult.TlsStatus.ERROR, result.getTlsStatus());
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(5));
    }

    @Test
    void aProbeStillRunningWhenItIsNoLongerWaitedForIsClosed() throws Exception {
        CompletableFuture<Boolean> closed = new CompletableFuture<>();
        // Each line comes within the timeout, so only the wait for the probes as a whole ends it.
        PortTlsResult result = probe(1, (in, out) -> {
            out.write("220 probe\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            in.readLine();
            try {
                for (int i = 0; i < 60; i++) {
                    out.write("250-EXTENSION\r\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    Thread.sleep(500);
                }
                closed.complete(false);
            } catch (IOException e) {
                closed.complete(true);
            }
        });

        assertNull(result);
        assertTrue(closed.get(5, TimeUnit.SECONDS), "The server finds the connection closed");
    }

    private interface Answer {
        void answer(BufferedReader in, OutputStream out) throws Exception;
    }

    /**
     * Probes a local server that answers one connection after the one that finds its port open.
     *
     * @return The result for its port, or null when the probes ended without results.
     */
    private static PortTlsResult probe(int timeoutSeconds, Answer answer) throws Exception {
        try (ServerSocket server = new ServerSocket(0, 2, InetAddress.getLoopbackAddress())) {
            Thread.ofPlatform().daemon().start(() -> {
                try (Socket open = server.accept(); Socket client = server.accept()) {
                    answer.answer(new BufferedReader(new InputStreamReader(client.getInputStream())),
                            client.getOutputStream());
                } catch (Exception e) {
                    // The probe closed the connection.
                }
            });
            List<PortTlsResult> results = PortTlsChecker.checkPorts("probe.invalid", InetAddress.getLoopbackAddress(),
                    List.of(server.getLocalPort()), timeoutSeconds, "test.local");
            return results.isEmpty() ? null : results.getFirst();
        }
    }

    @Test
    void hostnameMatchesExactName() {
        assertTrue(PortTlsChecker.hostnameMatches("mx.example.com", List.of("mx.example.com")));
        assertTrue(PortTlsChecker.hostnameMatches("MX.Example.com.", List.of("mx.example.com")));
        assertFalse(PortTlsChecker.hostnameMatches("mx.example.com", List.of("mail.example.com")));
    }

    @Test
    void hostnameMatchesWildcardOneLabelOnly() {
        List<String> names = List.of("*.example.com");
        assertTrue(PortTlsChecker.hostnameMatches("mx.example.com", names));
        assertFalse(PortTlsChecker.hostnameMatches("a.mx.example.com", names));
        assertFalse(PortTlsChecker.hostnameMatches("example.com", names));
    }

    @Test
    void hostnameMatchesAnyListedName() {
        assertTrue(PortTlsChecker.hostnameMatches("mx2.example.com", List.of("mx1.example.com", "mx2.example.com")));
    }

    @Test
    void hostnameDoesNotMatchWithoutNames() {
        assertFalse(PortTlsChecker.hostnameMatches("mx.example.com", List.of()));
        assertFalse(PortTlsChecker.hostnameMatches("", List.of("mx.example.com")));
        assertFalse(PortTlsChecker.hostnameMatches(null, List.of("mx.example.com")));
    }

    @Test
    void certKeyWeakDependsOnAlgorithm() {
        assertTrue(result("RSA", 1024).isCertKeyWeak());
        assertFalse(result("RSA", 2048).isCertKeyWeak());
        assertTrue(result("EC", 224).isCertKeyWeak());
        assertFalse(result("EC", 256).isCertKeyWeak());
        assertFalse(result("EC", 384).isCertKeyWeak());
        assertFalse(result("Ed25519", 256).isCertKeyWeak());
        assertFalse(result(null, 0).isCertKeyWeak());
    }

    private static PortTlsResult result(String algorithm, int bits) {
        return PortTlsResult.builder("mx.example.com", 25)
                .certKeyAlgorithm(algorithm)
                .certKeyBits(bits)
                .build();
    }
}
