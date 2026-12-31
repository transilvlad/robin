package com.mimecast.robin.storage.s3;

import com.mimecast.robin.config.S3Config;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.ZonedDateTime;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Stores objects in a bucket of an S3 compatible store.
 * <p>Requests are signed here and sent with the HTTP client Robin already has, so no vendor SDK is needed.
 */
public class S3Client {
    private static final MediaType MESSAGE = MediaType.get("message/rfc822");
    private static final Pattern ERROR_CODE = Pattern.compile("<Code>([^<]{1,100})</Code>");
    // An error answer is read up to this many bytes.
    private static final long MAX_ERROR_BYTES = 4096;

    private static volatile OkHttpClient shared;
    private static volatile String sharedTimeouts;

    /**
     * Stores a message file.
     *
     * @param config   S3 configuration.
     * @param key      Object key.
     * @param file     Message file.
     * @param metadata User metadata, by name without the {@code x-amz-meta-} prefix; values in printable ASCII.
     * @throws IOException If the store cannot be reached or did not take the object.
     */
    public void put(S3Config config, String key, Path file, Map<String, String> metadata) throws IOException {
        MessageDigest digest = S3Signer.digest();
        try (InputStream stream = Files.newInputStream(file)) {
            byte[] buffer = new byte[65536];
            int read;
            while ((read = stream.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
        }
        put(config, key, RequestBody.create(file.toFile(), MESSAGE), HexFormat.of().formatHex(digest.digest()), metadata);
    }

    /**
     * Stores a message held in memory.
     *
     * @param config   S3 configuration.
     * @param key      Object key.
     * @param bytes    Message.
     * @param metadata User metadata, by name without the {@code x-amz-meta-} prefix; values in printable ASCII.
     * @throws IOException If the store cannot be reached or did not take the object.
     */
    public void put(S3Config config, String key, byte[] bytes, Map<String, String> metadata) throws IOException {
        put(config, key, RequestBody.create(bytes, MESSAGE), S3Signer.sha256(bytes), metadata);
    }

    private void put(S3Config config, String key, RequestBody body, String payloadHash,
                     Map<String, String> metadata) throws IOException {
        HttpUrl target = target(config, key);
        // Signed as sent: the URL resolves dot segments, such as those of a prefix of a/../b.
        String path = target.encodedPath();

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("host", hostHeader(target));
        headers.put("x-amz-content-sha256", payloadHash);
        headers.put("x-amz-date", S3Signer.timestamp(ZonedDateTime.now()));
        metadata.forEach((name, value) -> headers.put("x-amz-meta-" + name, value));

        Request.Builder request = new Request.Builder().url(target).put(body);
        headers.forEach((name, value) -> {
            if (!name.equals("host")) {
                request.header(name, value);
            }
        });
        request.header("Authorization", S3Signer.authorization("PUT", path, headers, payloadHash,
                config.getRegion(), config.getAccessKey(), config.getSecretKey()));

        Response answer;
        try {
            answer = client(config).newCall(request.build()).execute();
        } catch (IOException e) {
            // Named, as the message of some is only a host name.
            throw new IOException("store not reached (" + e.getClass().getSimpleName() + ": " + e.getMessage() + ")", e);
        }
        try (Response response = answer) {
            if (!response.isSuccessful()) {
                throw new IOException("HTTP " + response.code() + errorCode(response));
            }
        }
    }

    /**
     * Builds the URL of an object, with the bucket in the path or in the host name as the settings say.
     *
     * @param config S3 configuration.
     * @param key    Object key.
     * @return URL of the object.
     * @throws IOException If no bucket is set, or it or the endpoint cannot be part of a URL.
     */
    static HttpUrl target(S3Config config, String key) throws IOException {
        String bucket = config.getBucket() == null ? "" : config.getBucket().trim();
        if (bucket.isEmpty()) {
            throw new IOException("no bucket is set");
        }
        HttpUrl endpoint = HttpUrl.parse(config.getEndpoint());
        if (endpoint == null) {
            throw new IOException("endpoint is not a URL");
        }
        HttpUrl.Builder url = endpoint.newBuilder();
        try {
            if (config.isPathStyle()) {
                url.encodedPath(S3Signer.encodePath("/" + bucket + "/" + key));
            } else {
                url.host(bucket + "." + endpoint.host());
                url.encodedPath(S3Signer.encodePath("/" + key));
            }
        } catch (IllegalArgumentException e) {
            throw new IOException("bucket cannot be part of a URL");
        }
        return url.build();
    }

    /**
     * Gets the code an S3 error answer names, such as {@code NoSuchBucket}.
     */
    private static String errorCode(Response response) {
        try {
            Matcher matcher = ERROR_CODE.matcher(response.peekBody(MAX_ERROR_BYTES).string());
            return matcher.find() ? " " + matcher.group(1) : "";
        } catch (IOException | RuntimeException e) {
            return "";
        }
    }

    private static String hostHeader(HttpUrl url) {
        String host = url.host().contains(":") ? "[" + url.host() + "]" : url.host();
        return url.port() == HttpUrl.defaultPort(url.scheme()) ? host : host + ":" + url.port();
    }

    private static OkHttpClient client(S3Config config) {
        String timeouts = config.getConnectTimeoutSeconds() + "/" + config.getReadTimeoutSeconds() + "/"
                + config.getWriteTimeoutSeconds();
        OkHttpClient current = shared;
        if (current != null && timeouts.equals(sharedTimeouts)) {
            return current;
        }
        synchronized (S3Client.class) {
            if (shared == null || !timeouts.equals(sharedTimeouts)) {
                OkHttpClient.Builder builder = shared != null ? shared.newBuilder() : new OkHttpClient.Builder();
                // A redirect would turn the PUT into a GET, whose answer says nothing of the object.
                shared = builder.followRedirects(false).followSslRedirects(false)
                        .connectTimeout(config.getConnectTimeoutSeconds(), TimeUnit.SECONDS)
                        .readTimeout(config.getReadTimeoutSeconds(), TimeUnit.SECONDS)
                        .writeTimeout(config.getWriteTimeoutSeconds(), TimeUnit.SECONDS)
                        .build();
                sharedTimeouts = timeouts;
            }
            return shared;
        }
    }
}
