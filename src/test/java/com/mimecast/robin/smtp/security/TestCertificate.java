package com.mimecast.robin.smtp.security;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Self-signed certificate for {@code localhost}, made for the test that uses it.
 */
public final class TestCertificate {
    private static final char[] PASSWORD = "test-only-password".toCharArray();

    private final KeyStore keyStore;
    private final Path store;

    /**
     * Constructs a new TestCertificate instance.
     *
     * @param dir Directory to make it in.
     * @throws Exception Unable to make it.
     */
    public TestCertificate(Path dir) throws Exception {
        store = dir.resolve("localhost.p12");
        Path output = dir.resolve("localhost.log");
        String executable = System.getProperty("os.name").startsWith("Windows") ? "keytool.exe" : "keytool";
        Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", executable).toString(),
                "-genkeypair", "-alias", "test", "-keyalg", "EC", "-dname", "CN=localhost", "-ext", "san=dns:localhost",
                "-validity", "2", "-storetype", "PKCS12", "-keystore", store.toString(), "-storepass", new String(PASSWORD))
                .redirectErrorStream(true).redirectOutput(output.toFile()).start();
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("Certificate generation timed out");
        }
        if (process.exitValue() != 0) {
            throw new IllegalStateException(Files.readString(output));
        }
        keyStore = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(store)) {
            keyStore.load(input, PASSWORD);
        }
    }

    /**
     * Gets a context for a server that presents the certificate.
     *
     * @return SSLContext instance.
     * @throws Exception Unable to use it.
     */
    public SSLContext serverContext() throws Exception {
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(keyStore, PASSWORD);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), null, null);
        return context;
    }

    /**
     * Gets the digest a TLSA record names the certificate with.
     *
     * @return Hexadecimal SHA-256.
     * @throws Exception Unable to make it.
     */
    public String sha256() throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(keyStore.getCertificate("test").getEncoded()));
    }

    /**
     * Gets the server configuration that trusts nothing but the certificate.
     *
     * @return Properties by name.
     */
    public Map<String, Object> trustStore() {
        return Map.of("truststore", store.toString(), "truststorepassword", new String(PASSWORD));
    }

    /**
     * Gets a trust manager that trusts nothing but the certificate.
     *
     * @return X509TrustManager instance.
     * @throws Exception Unable to use it.
     */
    public X509TrustManager trustManager() throws Exception {
        KeyStore trusted = KeyStore.getInstance("PKCS12");
        trusted.load(null, null);
        trusted.setCertificateEntry("test", keyStore.getCertificate("test"));
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(trusted);
        for (TrustManager manager : trust.getTrustManagers()) {
            if (manager instanceof X509TrustManager x509) {
                return x509;
            }
        }
        throw new IllegalStateException("No X509TrustManager found");
    }
}
