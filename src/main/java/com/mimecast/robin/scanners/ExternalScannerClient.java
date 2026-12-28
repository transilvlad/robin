package com.mimecast.robin.scanners;

import com.google.gson.JsonObject;
import com.mimecast.robin.config.server.ScannerConfig.Stage;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.BufferedSink;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Authenticated, bounded inline scanner transport using the platform TLS trust store or a stage's own CA file.
 *
 * <p>Returns the parsed response body; protocol validation is left to the caller so it applies to every transport.
 */
public final class ExternalScannerClient {
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build();
    // One per CA file for the life of the process, so that a stage's connections are reused.
    private static final Map<Path, Trust> TRUST = new ConcurrentHashMap<>();

    private record Trust(SSLSocketFactory factory, X509TrustManager manager) {
    }

    /**
     * Indicates an HTTP response other than the protocol's success status.
     */
    public static final class HttpStatusException extends IOException {
        private final int statusCode;

        /**
         * Creates an exception for a scanner HTTP response other than 200.
         *
         * @param statusCode HTTP response status.
         */
        public HttpStatusException(int statusCode) {
            super("Scanner returned HTTP " + statusCode);
            this.statusCode = statusCode;
        }

        /**
         * @return HTTP response status.
         */
        public int getStatusCode() {
            return statusCode;
        }
    }

    /**
     * Sends a scan request to a configured stage.
     */
    @FunctionalInterface
    public interface Transport {
        /**
         * Scans a message.
         *
         * @param stage   Scanner stage.
         * @param request Scan request.
         * @return Parsed, unvalidated response body.
         * @throws IOException If the scan cannot be completed.
         */
        JsonObject scan(Stage stage, ScanRequest request) throws IOException;
    }

    private ExternalScannerClient() {
    }

    /**
     * Posts a scan request using the shared HTTP client.
     *
     * @param stage   Scanner stage.
     * @param request Scan request.
     * @return Parsed, unvalidated response body.
     * @throws IOException If the call fails or the response is not strict UTF-8 JSON within the size limit.
     */
    public static JsonObject scan(Stage stage, ScanRequest request) throws IOException {
        return scan(CLIENT, stage, request);
    }

    static JsonObject scan(OkHttpClient baseClient, Stage stage, ScanRequest request) throws IOException {
        if (!"https".equalsIgnoreCase(stage.url().getScheme())) {
            throw new IOException("Scanner requires HTTPS");
        }
        // The call timeout also covers reading the response body.
        OkHttpClient.Builder builder = baseClient.newBuilder().callTimeout(stage.timeoutSeconds(), TimeUnit.SECONDS)
                .connectTimeout(stage.timeoutSeconds(), TimeUnit.SECONDS)
                .readTimeout(stage.timeoutSeconds(), TimeUnit.SECONDS)
                .writeTimeout(stage.timeoutSeconds(), TimeUnit.SECONDS)
                .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false);
        if (stage.caFile() != null) {
            Trust trust = trust(stage.caFile());
            builder.sslSocketFactory(trust.factory(), trust.manager());
        }
        OkHttpClient client = builder.build();
        String base = stage.url().toASCIIString().replaceAll("/+$", "");
        Request post = new Request.Builder().url(base + "/v1/scan")
                .header("Authorization", "Bearer " + stage.token())
                .header("Accept", "application/json")
                .post(body(request))
                .build();
        try (Response response = client.newCall(post).execute()) {
            if (response.code() != 200) {
                throw new HttpStatusException(response.code());
            }
            ResponseBody body = response.body();
            MediaType type = body == null ? null : body.contentType();
            if (type == null || !type.type().equals("application") || !type.subtype().equals("json")
                    || !StandardCharsets.UTF_8.equals(type.charset(StandardCharsets.UTF_8))) {
                throw new IOException("Scanner response must use UTF-8 application/json");
            }
            try (InputStream input = body.byteStream()) {
                byte[] bytes = input.readNBytes(stage.maxResponseBytes() + 1);
                if (bytes.length > stage.maxResponseBytes()) {
                    throw new IOException("Scanner response size limit exceeded");
                }
                try {
                    return ScannerProtocol.parse(StandardCharsets.UTF_8.newDecoder()
                            .decode(ByteBuffer.wrap(bytes)).toString());
                } catch (CharacterCodingException e) {
                    throw new IOException("Invalid scanner response UTF-8");
                }
            }
        }
    }

    private static Trust trust(Path caFile) throws IOException {
        Trust cached = TRUST.get(caFile);
        if (cached != null) {
            return cached;
        }
        try (InputStream input = Files.newInputStream(caFile)) {
            KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
            store.load(null, null);
            for (Certificate certificate : CertificateFactory.getInstance("X.509").generateCertificates(input)) {
                store.setCertificateEntry(String.valueOf(store.size()), certificate);
            }
            if (store.size() == 0) {
                throw new IOException("Scanner CA file holds no certificate");
            }
            TrustManagerFactory managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            managers.init(store);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, managers.getTrustManagers(), null);
            Trust trust = new Trust(context.getSocketFactory(), (X509TrustManager) managers.getTrustManagers()[0]);
            TRUST.put(caFile, trust);
            return trust;
        } catch (GeneralSecurityException e) {
            throw new IOException("Scanner CA file is not usable", e);
        }
    }

    private static RequestBody body(ScanRequest request) {
        return new RequestBody() {
            @Override
            public MediaType contentType() {
                return JSON;
            }

            @Override
            public long contentLength() {
                return request.getContentLength();
            }

            @Override
            public void writeTo(BufferedSink sink) throws IOException {
                request.writeTo(sink.outputStream());
            }
        };
    }
}
