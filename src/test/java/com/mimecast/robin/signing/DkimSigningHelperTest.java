package com.mimecast.robin.signing;

import com.mimecast.robin.main.Config;
import com.mimecast.robin.metrics.MetricsRegistry;
import com.mimecast.robin.main.Factories;
import com.mimecast.robin.queue.RelaySession;
import com.mimecast.robin.scanners.DkimSigningLookup;
import com.mimecast.robin.scanners.DkimSigningLookupStub;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.session.Session;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Isolated // Replaces the DKIM signing configuration, lookup and signer, and the metrics registry.
class DkimSigningHelperTest {
    private static final String MESSAGE = "From: author@example.com\r\nSubject: test\r\n\r\nbody\r\n";

    @TempDir
    Path directory;

    private PrometheusMeterRegistry metrics;

    @BeforeEach
    void setUp() {
        metrics = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        MetricsRegistry.register(metrics, null);
    }

    @AfterEach
    void tearDown() {
        MetricsRegistry.register(null, null);
    }

    @Test
    void signingOneQueueFileLeavesTheFilesItIsLinkedToUnchanged() throws Exception {
        // Each relay session of a message is queued as a hard link to the received message.
        Path received = Files.writeString(directory.resolve("received.eml"), MESSAGE);
        boolean posix = Files.getFileStore(received).supportsFileAttributeView(PosixFileAttributeView.class);
        if (posix) {
            Files.setPosixFilePermissions(received, PosixFilePermissions.fromString("rw-r-----"));
        }
        Path first = directory.resolve("qeml-first-0.eml");
        Path second = directory.resolve("qeml-second-0.eml");
        try {
            Files.createLink(first, received);
            Files.createLink(second, received);
        } catch (IOException | UnsupportedOperationException e) {
            Assumptions.abort("This file system cannot link files");
        }

        sign(first, "v=1; d=example.com; s=first");
        sign(second, "v=1; d=example.com; s=second");

        assertEquals("DKIM-Signature: v=1; d=example.com; s=first\r\n" + MESSAGE, read(first));
        assertEquals("DKIM-Signature: v=1; d=example.com; s=second\r\n" + MESSAGE, read(second),
                "Each session's file carries only its own signature");
        assertEquals(MESSAGE, read(received), "The received message is left as received");
        if (posix) {
            assertEquals(PosixFilePermissions.fromString("rw-r-----"), Files.getPosixFilePermissions(first),
                    "The signed file keeps the permissions it had");
        }
    }

    @Test
    void aMessageIsNotSignedOrQueuedWhileItsSigningLookupFails() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        Path message = Files.writeString(directory.resolve("qeml-unsigned-0.eml"), MESSAGE);
        RelaySession relaySession = new RelaySession(new Session().addEnvelope(
                new MessageEnvelope().setMail("author@example.com").setFile(message.toString())));

        Map<String, Object> server = Config.getServer().getMap();
        Object rspamd = server.get("rspamd");
        server.put("rspamd", Map.of("dkimSigning", Map.of("enabled", true, "backend", "native",
                "jdbcUrl", "jdbc:postgresql://127.0.0.1:" + closedPort + "/robin", "connectionTimeoutMillis", 500L,
                "keyPath", directory + "/$domain.$selector.key", "signingQuery", "SELECT 1 WHERE ? IS NOT NULL")));
        DkimSigningLookup.close();
        try {
            long started = System.nanoTime();
            IOException failure = assertThrows(IOException.class,
                    () -> DkimSigningHelper.applyDkimSignaturesIfEnabled(relaySession));
            assertTrue(failure.getMessage().contains("example.com"), failure.getMessage());
            assertTrue(System.nanoTime() - started < 5_000_000_000L, "Bounded by the connection timeout");
            assertEquals(MESSAGE, read(message), "Left unsigned, for its sender to retry");
            assertEquals(1.0, failures("example.com", "lookup_failed"));
        } finally {
            DkimSigningLookup.close();
            if (rspamd == null) {
                server.remove("rspamd");
            } else {
                server.put("rspamd", rspamd);
            }
        }
    }

    @Test
    void aMessageIsNotSignedOrQueuedWhileItsSignerFails() throws Exception {
        Path message = Files.writeString(directory.resolve("qeml-unsigned-0.eml"), MESSAGE);
        RelaySession relaySession = relaySession(message);
        Files.writeString(directory.resolve("example.com.s1.key"),
                "-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----\n");

        withSigning(Map.of("enabled", true, "keyPath", directory + "/$domain.$selector.key"),
                List.<String[]>of(new String[]{"example.com", "s1"}), () -> {
                    // A signer that is down or refuses, as Rspamd answering with an error.
                    Factories.setDkimSigner(() -> (DkimSigner) (file, domain, selector, key) -> Optional.empty());
                    IOException noSignature = assertThrows(IOException.class,
                            () -> DkimSigningHelper.applyDkimSignaturesIfEnabled(relaySession));
                    assertTrue(noSignature.getMessage().contains("domain=example.com"), noSignature.getMessage());
                    assertEquals(MESSAGE, read(message), "Left unsigned, for its sender to retry");

                    // A signer that cannot be reached.
                    Factories.setDkimSigner(() -> new DkimSigner() {
                        @Override
                        public Optional<String> sign(java.io.File file, String domain, String selector, String key)
                                throws IOException {
                            throw new IOException("Connection refused");
                        }
                    });
                    IOException unreachable = assertThrows(IOException.class,
                            () -> DkimSigningHelper.applyDkimSignaturesIfEnabled(relaySession));
                    assertTrue(unreachable.getMessage().contains("Connection refused"), unreachable.getMessage());
                    assertEquals(MESSAGE, read(message), "Left unsigned, for its sender to retry");
                    assertEquals(2.0, failures("example.com", "signer_failed"));
                    assertNull(metrics.find("robin.dkim.signed").counter());
                });
    }

    @Test
    void aKeyThatIsMissingOrInvalidLeavesOnlyItsSignatureOutRatherThanHoldTheMessage() throws Exception {
        Path message = Files.writeString(directory.resolve("qeml-signed-0.eml"), MESSAGE);
        RelaySession relaySession = relaySession(message);
        Files.writeString(directory.resolve("example.com.present.key"), pem(rsaKey()));
        Files.writeString(directory.resolve("example.com.invalid.key"), "-----BEGIN PRIVATE KEY-----\n%%%\n");

        withSigning(Map.of("enabled", true, "keyPath", directory + "/$domain.$selector.key"),
                List.of(new String[]{"example.com", "missing"}, new String[]{"example.com", "invalid"},
                        new String[]{"example.com", "present"}), () -> {
                    Factories.setDkimSigner(() -> (DkimSigner) (file, domain, selector, key) ->
                            Optional.of("v=1; d=" + domain + "; s=" + selector));

                    DkimSigningHelper.applyDkimSignaturesIfEnabled(relaySession);

                    assertEquals("DKIM-Signature: v=1; d=example.com; s=present\r\n" + MESSAGE, read(message));
                    assertEquals(2.0, failures("example.com", "key_missing"), "One for each key left out");
                    assertEquals(1.0, metrics.get("robin.dkim.signed").tag("domain", "example.com").counter().count());
                });
    }

    @Test
    void aMessageWhoseOnlyKeyTheNativeSignerCannotUseIsSentUnsigned() throws Exception {
        Path message = Files.writeString(directory.resolve("qeml-unsigned-0.eml"), MESSAGE);
        RelaySession relaySession = relaySession(message);
        // Rspamd could sign with an Ed25519 key; the native signer cannot.
        Files.writeString(directory.resolve("example.com.s1.key"),
                pem(KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPrivate()));

        withSigning(Map.of("enabled", true, "backend", "native", "keyPath", directory + "/$domain.$selector.key"),
                List.<String[]>of(new String[]{"example.com", "s1"}), () -> {
                    DkimSigningHelper.applyDkimSignaturesIfEnabled(relaySession);
                    assertEquals(MESSAGE, read(message), "Sent unsigned rather than held");
                    assertEquals(1.0, failures("example.com", "key_missing"));

                    Files.writeString(directory.resolve("example.com.s1.key"), pem(rsaKey()));
                    DkimSigningHelper.applyDkimSignaturesIfEnabled(relaySession);
                    assertTrue(read(message).startsWith("DKIM-Signature: ")
                            && read(message).contains("s=s1; d=example.com;"), read(message));
                });
    }

    @Test
    void keysAreCheckedForTheSignerTheyAreFor() throws Exception {
        DkimSigner nativeSigner = new NativeDkimSigner();
        DkimSigner rspamd = new RspamdDkimSigner("localhost", 11333);
        DkimSigner plugin = (file, domain, selector, key) -> Optional.empty();
        PrivateKey rsa = rsaKey();
        String ed25519 = pem(KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPrivate());
        String base64 = Base64.getEncoder().encodeToString(rsa.getEncoded());

        assertEquals(base64, DkimSigningHelper.privateKey(pem(rsa), nativeSigner));
        assertEquals(base64, DkimSigningHelper.privateKey(pem(rsa).replace("\n", "\r\n"), rspamd));
        assertEquals(base64, DkimSigningHelper.privateKey(base64, nativeSigner), "PEM armour is optional");
        DkimSigningHelper.privateKey(ed25519, rspamd);
        DkimSigningHelper.privateKey("-----BEGIN RSA PRIVATE KEY-----\nMAA=\n-----END RSA PRIVATE KEY-----\n", rspamd);
        assertEquals("AAAA", DkimSigningHelper.privateKey("AAAA", plugin), "A plugin's own keys are its to check");

        for (String invalid : List.of("", "-----BEGIN PRIVATE KEY-----\n-----END PRIVATE KEY-----\n", "%%%",
                "-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----\n",
                "-----BEGIN ENCRYPTED PRIVATE KEY-----\n" + base64 + "\n-----END ENCRYPTED PRIVATE KEY-----\n",
                "-----BEGIN RSA PRIVATE KEY-----\nAAAA\n-----END RSA PRIVATE KEY-----\n")) {
            assertThrows(IOException.class, () -> DkimSigningHelper.privateKey(invalid, rspamd), invalid);
        }
        assertThrows(IOException.class, () -> DkimSigningHelper.privateKey(ed25519, nativeSigner));
        assertThrows(IOException.class, () -> DkimSigningHelper.privateKey("%%%", plugin));
        assertThrows(IOException.class, () -> DkimSigningHelper.privateKey("", plugin));
    }

    /**
     * Runs a test with the given DKIM signing configuration and lookup rows, restoring both after.
     */
    private static void withSigning(Map<String, Object> dkimSigning, List<String[]> rows, SigningTest test)
            throws Exception {
        Map<String, Object> server = Config.getServer().getMap();
        Object rspamd = server.get("rspamd");
        server.put("rspamd", Map.of("dkimSigning", dkimSigning));
        DkimSigningLookupStub.install(rows);
        try {
            test.run();
        } finally {
            Factories.setDkimSigner(null);
            DkimSigningLookup.close();
            if (rspamd == null) {
                server.remove("rspamd");
            } else {
                server.put("rspamd", rspamd);
            }
        }
    }

    @FunctionalInterface
    private interface SigningTest {
        void run() throws Exception;
    }

    private double failures(String domain, String reason) {
        return metrics.get("robin.dkim.signing.failures").tag("domain", domain).tag("reason", reason).counter().count();
    }

    private static RelaySession relaySession(Path message) {
        return new RelaySession(new Session().addEnvelope(
                new MessageEnvelope().setMail("author@example.com").setFile(message.toString())));
    }

    static PrivateKey rsaKey() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(1024);
        return generator.generateKeyPair().getPrivate();
    }

    static String pem(PrivateKey key) {
        return "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder(64, new byte[]{'\n'})
                .encodeToString(key.getEncoded()) + "\n-----END PRIVATE KEY-----\n";
    }

    private static void sign(Path file, String signature) throws IOException {
        DkimSigningHelper.prependDkimSignatures(file.toFile(), Files.readAllBytes(file), List.of(signature));
    }

    private static String read(Path file) throws IOException {
        return Files.readString(file, StandardCharsets.US_ASCII);
    }
}
