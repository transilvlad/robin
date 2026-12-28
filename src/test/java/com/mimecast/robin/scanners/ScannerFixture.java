package com.mimecast.robin.scanners;

import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.Base64;
import java.util.concurrent.TimeUnit;

/**
 * Fictional HTTPS scanner with an isolated test CA; never changes JVM-wide TLS settings.
 */
public final class ScannerFixture implements AutoCloseable {
    private final MockWebServer server = new MockWebServer();
    private final OkHttpClient client;

    public ScannerFixture(Path directory) throws Exception {
        Tls tls = certificates(directory);
        client = tls.client();
        server.useHttps(tls.context().getSocketFactory(), false);
        server.start();
    }

    public MockWebServer server() {
        return server;
    }

    /** Runs the actual HTTP client, trusting only this fixture's certificate. */
    public ExternalScannerClient.Transport transport() {
        return (stage, request) -> ExternalScannerClient.scan(client, stage, request);
    }

    public static MockResponse json(String body) {
        return new MockResponse().setHeader("Content-Type", "application/json; charset=utf-8").setBody(body);
    }

    @Override
    public void close() throws Exception {
        server.shutdown();
        client.connectionPool().evictAll();
        client.dispatcher().executorService().shutdown();
    }

    public record Tls(SSLContext context, OkHttpClient client, Path caFile) {
    }

    static Tls certificates(Path directory) throws Exception {
        String executable = System.getProperty("os.name").startsWith("Windows") ? "keytool.exe" : "keytool";
        Path storePath = directory.resolve("scanner.p12");
        Path output = directory.resolve("keytool.log");
        Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", executable).toString(),
                "-genkeypair", "-alias", "scanner", "-keyalg", "RSA", "-dname", "CN=localhost",
                "-ext", "SAN=dns:localhost", "-validity", "2", "-storetype", "PKCS12",
                "-keystore", storePath.toString(), "-storepass", "test-only-password")
                .redirectErrorStream(true).redirectOutput(output.toFile()).start();
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("Certificate generation timed out");
        }
        if (process.exitValue() != 0) {
            throw new IllegalStateException("Certificate generation failed: " + Files.readString(output));
        }
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(storePath)) {
            store.load(input, "test-only-password".toCharArray());
        }
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, "test-only-password".toCharArray());
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(store);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), trust.getTrustManagers(), null);
        OkHttpClient client = new OkHttpClient.Builder().sslSocketFactory(context.getSocketFactory(),
                (X509TrustManager) trust.getTrustManagers()[0]).build();
        Path caFile = directory.resolve("scanner.pem");
        Files.writeString(caFile, "-----BEGIN CERTIFICATE-----\n"
                + Base64.getMimeEncoder().encodeToString(store.getCertificate("scanner").getEncoded())
                + "\n-----END CERTIFICATE-----\n");
        return new Tls(context, client, caFile);
    }
}
