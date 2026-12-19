package com.mimecast.robin.signing;

import com.mimecast.robin.main.Config;
import com.mimecast.robin.metrics.MetricsRegistry;
import com.mimecast.robin.mime.EmailParser;
import com.mimecast.robin.mime.headers.ChaosHeaders;
import com.mimecast.robin.main.Factories;
import com.mimecast.robin.queue.RelaySession;
import com.mimecast.robin.scanners.DkimSigningLookup;
import com.mimecast.robin.scanners.DkimSigningLookupStub;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.session.Session;
import com.google.gson.Gson;
import io.micrometer.core.instrument.Counter;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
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
                    // A signer that cannot be reached, or that answers with an error.
                    Factories.setDkimSigner(() -> new DkimSigner() {
                        @Override
                        public Optional<String> sign(java.io.File file, String domain, String selector, String key)
                                throws IOException {
                            throw new IOException("Connection refused");
                        }
                    });
                    IOException unreachable = assertThrows(IOException.class,
                            () -> DkimSigningHelper.applyDkimSignaturesIfEnabled(relaySession));
                    assertTrue(unreachable.getMessage().contains("domain=example.com")
                            && unreachable.getMessage().contains("Connection refused"), unreachable.getMessage());
                    assertEquals(MESSAGE, read(message), "Left unsigned, for its sender to retry");
                    assertEquals(1.0, failures("example.com", "signer_failed"));
                    assertNull(metrics.find("robin.dkim.signed").counter());
                });
    }

    @Test
    void aSignerThatAnswersWithoutASignatureLeavesOnlyItOutRatherThanHoldTheMessage() throws Exception {
        Path message = Files.writeString(directory.resolve("qeml-declined-0.eml"), MESSAGE);
        RelaySession relaySession = relaySession(message);
        Files.writeString(directory.resolve("example.com.declined.key"), "AAAA");
        Files.writeString(directory.resolve("example.com.signed.key"), "BBBB");

        withSigning(Map.of("enabled", true, "keyPath", directory + "/$domain.$selector.key"),
                List.of(new String[]{"example.com", "declined"}, new String[]{"example.com", "signed"}), () -> {
                    // As Rspamd answers a key it cannot use, or when it is not set to sign what Robin sends it.
                    Factories.setDkimSigner(() -> (DkimSigner) (file, domain, selector, key) ->
                            "declined".equals(selector) ? Optional.empty() : Optional.of("v=1; s=" + selector));

                    DkimSigningHelper.applyDkimSignaturesIfEnabled(relaySession);

                    assertEquals("DKIM-Signature: v=1; s=signed\r\n" + MESSAGE, read(message));
                    assertEquals(1.0, failures("example.com", "signer_declined"));
                    assertNull(metrics.find("robin.dkim.signing.failures").tag("reason", "signer_failed").counter());
                });
    }

    @Test
    void aChaosHeaderFailsTheSignerForItsDomain() throws Exception {
        Path message = Files.writeString(directory.resolve("qeml-chaos-0.eml"), MESSAGE);
        RelaySession relaySession = relaySession(message);
        Files.writeString(directory.resolve("example.com.s1.key"), pem(rsaKey()));
        Files.writeString(directory.resolve("other.example.s1.key"), pem(rsaKey()));

        withSigning(Map.of("enabled", true, "backend", "native", "keyPath", directory + "/$domain.$selector.key"),
                List.<String[]>of(new String[]{"example.com", "s1"}, new String[]{"other.example", "s1"}), () -> {
                    IOException failed = assertThrows(IOException.class, () -> DkimSigningHelper.applyDkimSignaturesIfEnabled(
                            relaySession, chaos("X-Robin-Chaos: DkimSigner; domain=other.example")));
                    assertTrue(failed.getMessage().contains("domain=other.example"), failed.getMessage());
                    assertEquals(MESSAGE, read(message), "Left unsigned, for its sender to retry");
                    assertEquals(1.0, failures("other.example", "signer_failed"));

                    // A chaos header for another domain, or another target, leaves the signer alone.
                    DkimSigningHelper.applyDkimSignaturesIfEnabled(relaySession,
                            chaos("X-Robin-Chaos: DkimSigner; domain=unrelated.example\r\nX-Robin-Chaos: ClamAVClient"));
                    assertTrue(read(message).startsWith("DKIM-Signature:"), "Signed");
                });
    }

    private static ChaosHeaders chaos(String headers) throws IOException {
        try (EmailParser parser = new EmailParser(new java.io.ByteArrayInputStream(
                (headers + "\r\n\r\nbody\r\n").getBytes(StandardCharsets.UTF_8))).parse(true)) {
            return new ChaosHeaders(parser);
        }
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
    void aKeyTooShortForTheNativeSignerLeavesItsSignatureOutRatherThanHoldTheMessage() throws Exception {
        Path message = Files.writeString(directory.resolve("qeml-short-0.eml"), MESSAGE);
        RelaySession relaySession = relaySession(message);
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(512);
        Files.writeString(directory.resolve("example.com.short.key"), pem(generator.generateKeyPair().getPrivate()));
        Files.writeString(directory.resolve("example.com.long.key"), pem(rsaKey()));

        withSigning(Map.of("enabled", true, "backend", "native", "keyPath", directory + "/$domain.$selector.key"),
                List.of(new String[]{"example.com", "short"}, new String[]{"example.com", "long"}), () -> {
                    DkimSigningHelper.applyDkimSignaturesIfEnabled(relaySession);

                    String signed = read(message);
                    assertTrue(signed.contains("s=long; d=example.com;") && !signed.contains("s=short;"), signed);
                    assertEquals(1.0, failures("example.com", "key_missing"));
                    assertEquals(0.0, metrics.find("robin.dkim.signing.failures").tag("reason", "signer_failed")
                            .counters().stream().mapToDouble(Counter::count).sum());
                });
    }

    @Test
    void robinAdminSuppliesTheKeyWithoutTheSigningQueryOrKeyFiles() throws Exception {
        Path apiKey = Files.writeString(directory.resolve("api_key"), "secret-api-key\n");
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        try (MockWebServer admin = new MockWebServer()) {
            admin.start();
            // Neither the database nor the key path exists: robin-admin mode reads neither.
            Map<String, Object> signing = Map.of("enabled", true, "backend", "native", "keySource", "robin-admin",
                    "jdbcUrl", "jdbc:postgresql://127.0.0.1:" + closedPort + "/robin",
                    "signingQuery", "SELECT 1 WHERE ? IS NOT NULL", "keyPath", directory + "/$domain.$selector.key",
                    "robinAdmin", Map.of("url", admin.url("/").toString(), "apiKeyFile", apiKey.toString(),
                            "cacheSeconds", 0, "staleSeconds", 0));
            Map<String, Object> server = Config.getServer().getMap();
            Object rspamd = server.get("rspamd");
            server.put("rspamd", Map.of("dkimSigning", signing));
            DkimSigningLookup.close();
            RobinAdminDkimKeySource.reset();
            try {
                Path signed = Files.writeString(directory.resolve("qeml-signed-0.eml"), MESSAGE);
                admin.enqueue(new MockResponse().setResponseCode(200).setBody(new Gson().toJson(
                        Map.of("domain", "example.com", "selector", "admin1", "pem", pem(rsaKey())))));
                DkimSigningHelper.applyDkimSignaturesIfEnabled(relaySession(signed));
                assertTrue(read(signed).contains("s=admin1; d=example.com;"), read(signed));
                assertEquals(1.0, metrics.get("robin.dkim.signed").tag("domain", "example.com").counter().count());
                assertEquals("/api/dkim/signing-key?domain=example.com", admin.takeRequest().getPath());

                // A domain without an active selector is not signed, and not a failure.
                Path unsigned = Files.writeString(directory.resolve("qeml-unsigned-0.eml"), MESSAGE);
                admin.enqueue(new MockResponse().setResponseCode(404));
                DkimSigningHelper.applyDkimSignaturesIfEnabled(relaySession(unsigned));
                assertEquals(MESSAGE, read(unsigned));

                // A refused API key: only an administrator can fix it, so the message is not held.
                admin.enqueue(new MockResponse().setResponseCode(401));
                DkimSigningHelper.applyDkimSignaturesIfEnabled(relaySession(unsigned));
                assertEquals(MESSAGE, read(unsigned), "Sent unsigned rather than held");
                assertEquals(1.0, failures("example.com", "key_unauthorized"));

                // A key Robin Admin answers with that the signer cannot use, as a key file would be.
                admin.enqueue(new MockResponse().setResponseCode(200).setBody(
                        "{\"selector\":\"admin1\",\"pem\":\"-----BEGIN PRIVATE KEY-----\\nAAAA\\n\"}"));
                DkimSigningHelper.applyDkimSignaturesIfEnabled(relaySession(unsigned));
                assertEquals(MESSAGE, read(unsigned), "Sent unsigned rather than held");
                assertEquals(1.0, failures("example.com", "key_missing"));

                // Robin Admin failing with no last answer to use (staleSeconds 0): retrying can fix it, so it is deferred.
                admin.enqueue(new MockResponse().setResponseCode(503));
                IOException failed = assertThrows(IOException.class,
                        () -> DkimSigningHelper.applyDkimSignaturesIfEnabled(relaySession(unsigned)));
                assertTrue(failed.getMessage().contains("HTTP 503"), failed.getMessage());
                assertEquals(MESSAGE, read(unsigned), "Left unsigned, for its sender to retry");
                assertEquals(1.0, failures("example.com", "lookup_failed"));
                assertEquals(1.0, metrics.get("robin.dkim.signed").tag("domain", "example.com").counter().count());
            } finally {
                RobinAdminDkimKeySource.reset();
                DkimSigningLookup.close();
                if (rspamd == null) {
                    server.remove("rspamd");
                } else {
                    server.put("rspamd", rspamd);
                }
            }
        }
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
        // The bare key "rspamadm dkim_keygen -t ed25519" writes: 64 bytes that are no PKCS8 structure.
        String rawEd25519 = Base64.getEncoder().encodeToString(new byte[64]);
        assertEquals(rawEd25519, DkimSigningHelper.privateKey(rawEd25519 + "\n", rspamd), "Rspamd's own key form");
        assertEquals("AAAA", DkimSigningHelper.privateKey("AAAA", plugin), "A plugin's own keys are its to check");

        for (String invalid : List.of("", "-----BEGIN PRIVATE KEY-----\n-----END PRIVATE KEY-----\n", "%%%")) {
            assertThrows(IOException.class, () -> DkimSigningHelper.privateKey(invalid, rspamd), invalid);
        }
        assertThrows(IOException.class, () -> DkimSigningHelper.privateKey(ed25519, nativeSigner));
        assertThrows(IOException.class, () -> DkimSigningHelper.privateKey(rawEd25519, nativeSigner));
        assertThrows(IOException.class, () -> DkimSigningHelper.privateKey(
                "-----BEGIN RSA PRIVATE KEY-----\n" + base64 + "\n-----END RSA PRIVATE KEY-----\n", nativeSigner));
        KeyPairGenerator shortRsa = KeyPairGenerator.getInstance("RSA");
        shortRsa.initialize(512);
        String shortKey = pem(shortRsa.generateKeyPair().getPrivate());
        assertThrows(IOException.class, () -> DkimSigningHelper.privateKey(shortKey, nativeSigner));
        DkimSigningHelper.privateKey(shortKey, rspamd);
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
