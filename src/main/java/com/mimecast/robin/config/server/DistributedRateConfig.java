package com.mimecast.robin.config.server;

import java.util.Map;

/**
 * Configuration for distributed rate limiting via Redis.
 *
 * <p>When enabled, {@link com.mimecast.robin.smtp.security.ConnectionTracker} delegates
 * to a Redis-backed store so that connection state is shared across cluster nodes.
 *
 * <p>Loaded from {@code distributed-rate.json5}.
 */
public class DistributedRateConfig extends RedisConfig {

    /**
     * Constructs a new DistributedRateConfig instance.
     *
     * @param map Configuration map, or {@code null} for defaults.
     */
    public DistributedRateConfig(Map<String, Object> map) {
        super(map, 500);
    }

    /**
     * Whether distributed rate limiting is enabled.
     *
     * @return {@code true} if enabled.
     */
    public boolean isEnabled() {
        return getBooleanProperty("enabled", false);
    }

    /**
     * Key prefix for all Redis keys written by this store.
     *
     * @return Key prefix (default: {@code robin:conn:}).
     */
    public String getKeyPrefix() {
        return getStringProperty("keyPrefix", "robin:conn:");
    }

    /**
     * TTL in seconds applied to Redis keys to prevent unbounded growth.
     *
     * @return TTL seconds between 1 and 86400 (default: {@code 600}).
     */
    public int getKeyTtlSeconds() {
        return Math.toIntExact(getLongProperty("keyTtlSeconds", 600, 1, 86400));
    }

    /**
     * How long a shared concurrency slot is held without renewal, such as after its node stops.
     * The node renews the slots it holds every third of this time.
     *
     * @return Lease seconds between 3 and 3600 (default: {@code 60}).
     */
    public int getLeaseSeconds() {
        return Math.toIntExact(getLongProperty("leaseSeconds", 60, 3, 3600));
    }

    /**
     * How long calls fail at once, using process-local limits, after Redis was found unavailable.
     *
     * @return Retry seconds between 1 and 300 (default: {@code 5}).
     */
    public int getRetrySeconds() {
        return Math.toIntExact(getLongProperty("retrySeconds", 5, 1, 300));
    }

    @Override
    public void validate() {
        super.validate();
        getKeyTtlSeconds();
        getLeaseSeconds();
        getRetrySeconds();
    }
}
