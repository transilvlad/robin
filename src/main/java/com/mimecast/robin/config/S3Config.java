package com.mimecast.robin.config;

import java.util.Locale;
import java.util.Map;

/**
 * Typed S3 storage configuration.
 * <p>Works with any store that speaks the S3 API, self-hosted ones included.
 */
public class S3Config extends BasicConfig {
    /**
     * Default retry count of messages queued for S3 storage.
     */
    public static final int DEFAULT_MAX_RETRY_COUNT = 30;

    public S3Config(Map<String, Object> map) {
        super(map);
    }

    public boolean isEnabled() {
        return getBooleanProperty("enabled", false);
    }

    /**
     * Whether messages are stored while the client waits.
     *
     * @return true for mode {@code sync}; false for {@code async}, the default, which stores from the queue.
     */
    public boolean isSync() {
        return "sync".equalsIgnoreCase(getStringProperty("mode", "async"));
    }

    /**
     * Gets the endpoint of the store.
     *
     * @return URL without a path, or of Amazon S3 for the region when none is set.
     */
    public String getEndpoint() {
        String endpoint = getStringProperty("endpoint", "");
        if (endpoint == null || endpoint.isBlank()) {
            return "https://s3." + getRegion() + ".amazonaws.com";
        }
        endpoint = endpoint.trim();
        while (endpoint.endsWith("/")) {
            endpoint = endpoint.substring(0, endpoint.length() - 1);
        }
        return endpoint;
    }

    public String getRegion() {
        String region = getStringProperty("region", "us-east-1");
        return region == null || region.isBlank() ? "us-east-1" : region.trim();
    }

    public String getBucket() {
        return getStringProperty("bucket", "");
    }

    public String getAccessKey() {
        String accessKey = getStringProperty("accessKey", "");
        return accessKey == null ? "" : accessKey.trim();
    }

    public String getSecretKey() {
        String secretKey = getStringProperty("secretKey", "");
        return secretKey == null ? "" : secretKey.trim();
    }

    /**
     * Whether the bucket is named in the path and not in the host name.
     *
     * @return By default true with an endpoint of your own, as self-hosted stores expect, and false for Amazon S3.
     */
    public boolean isPathStyle() {
        String endpoint = getStringProperty("endpoint", "");
        return getBooleanProperty("pathStyle", endpoint != null && !endpoint.isBlank());
    }

    /**
     * Gets the prefix of object keys.
     *
     * @return Prefix with no leading slash, ending in one unless empty.
     */
    public String getKeyPrefix() {
        String prefix = getStringProperty("keyPrefix", "");
        if (prefix == null) {
            return "";
        }
        prefix = prefix.trim();
        while (prefix.startsWith("/")) {
            prefix = prefix.substring(1);
        }
        return prefix.isEmpty() || prefix.endsWith("/") ? prefix : prefix + "/";
    }

    public boolean isInbound() {
        return getBooleanProperty("inbound", true);
    }

    public boolean isOutbound() {
        return getBooleanProperty("outbound", true);
    }

    /**
     * Whether the sender and recipients of the envelope are stored as object metadata.
     */
    public boolean isEnvelopeMetadata() {
        return getBooleanProperty("envelopeMetadata", true);
    }

    public int getInlineSaveMaxAttempts() {
        return Math.max(1, Math.toIntExact(getLongProperty("inlineSaveMaxAttempts", 2L)));
    }

    public int getInlineSaveRetryDelay() {
        return Math.max(0, Math.toIntExact(getLongProperty("inlineSaveRetryDelay", 3L)));
    }

    /**
     * Gets what happens to a message that could not be stored while the client waited.
     *
     * @return {@code retry}, the default, or {@code bounce}.
     */
    public String getFailureBehaviour() {
        String behaviour = getStringProperty("failureBehaviour", "retry");
        return behaviour == null ? "retry" : behaviour.trim().toLowerCase(Locale.ROOT);
    }

    public int getMaxRetryCount() {
        return Math.max(0, Math.toIntExact(getLongProperty("maxRetryCount", (long) DEFAULT_MAX_RETRY_COUNT)));
    }

    /**
     * Whether the sender is notified once a queued message ran out of retries.
     */
    public boolean isBounce() {
        return getBooleanProperty("bounce", false);
    }

    public long getConnectTimeoutSeconds() {
        return Math.max(1, getLongProperty("connectTimeoutSeconds", 10L));
    }

    public long getReadTimeoutSeconds() {
        return Math.max(1, getLongProperty("readTimeoutSeconds", 30L));
    }

    public long getWriteTimeoutSeconds() {
        return Math.max(1, getLongProperty("writeTimeoutSeconds", 60L));
    }
}
