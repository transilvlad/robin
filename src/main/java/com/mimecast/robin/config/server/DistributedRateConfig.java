package com.mimecast.robin.config.server;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Configuration for distributed rate limiting via Redis.
 *
 * <p>When enabled, {@link com.mimecast.robin.smtp.security.ConnectionTracker} delegates
 * to a Redis-backed store so that connection state is shared across cluster nodes.
 *
 * <p>Loaded from {@code distributed-rate.json5}.
 */
public class DistributedRateConfig {
    private final Map<String, Object> map;

    /**
     * Constructs a new DistributedRateConfig instance.
     *
     * @param map Configuration map, or {@code null} for defaults.
     */
    public DistributedRateConfig(Map<String, Object> map) {
        this.map = map != null ? map : Collections.emptyMap();
    }

    /**
     * Whether distributed rate limiting is enabled.
     *
     * @return {@code true} if enabled.
     */
    public boolean isEnabled() {
        return map.containsKey("enabled") && (Boolean) map.get("enabled");
    }

    /**
     * Redis host.
     *
     * @return Host string (default: {@code localhost}).
     */
    public String getHost() {
        Object value = map.get("host");
        return value instanceof String ? (String) value : "localhost";
    }

    /**
     * Redis port.
     *
     * @return Port number (default: {@code 6379}).
     */
    public int getPort() {
        Object value = map.get("port");
        return value instanceof Number ? ((Number) value).intValue() : 6379;
    }

    /**
     * Redis password.
     *
     * @return Password string, empty if not required.
     */
    public String getPassword() {
        Object value = map.get("password");
        return value instanceof String ? (String) value : "";
    }

    /**
     * Redis ACL user.
     *
     * @return User name, empty for the default user.
     */
    public String getUser() {
        Object value = map.get("user");
        return value instanceof String ? (String) value : "";
    }

    /**
     * Whether connections to Redis, and to its sentinels, use TLS.
     * <p>The server's certificate must be trusted by the JVM and name the host connected to.
     *
     * @return True for TLS (default: {@code false}).
     */
    public boolean isTls() {
        return Boolean.TRUE.equals(map.get("tls"));
    }

    /**
     * Name of the master Redis Sentinel monitors, which turns Sentinel on.
     * <p>With Sentinel, {@code host} and {@code port} are not used: the sentinels give the
     * current master, and Robin follows it when they fail over.
     *
     * @return Master name, empty when Redis is reached directly (default).
     */
    public String getSentinelMaster() {
        Object value = sentinel().get("master");
        return value instanceof String ? ((String) value).trim() : "";
    }

    /**
     * Sentinels to ask for the master.
     *
     * @return {@code host:port} entries.
     */
    public List<String> getSentinelNodes() {
        Object value = sentinel().get("nodes");
        if (!(value instanceof List<?> nodes)) {
            return List.of();
        }
        return nodes.stream().map(String::valueOf).map(String::trim).filter(node -> !node.isEmpty()).toList();
    }

    /**
     * ACL user for the sentinels.
     *
     * @return User name, empty for the default user.
     */
    public String getSentinelUser() {
        Object value = sentinel().get("user");
        return value instanceof String ? (String) value : "";
    }

    /**
     * Password for the sentinels.
     *
     * @return Password, empty if the sentinels require none.
     */
    public String getSentinelPassword() {
        Object value = sentinel().get("password");
        return value instanceof String ? (String) value : "";
    }

    private Map<?, ?> sentinel() {
        Object value = map.get("sentinel");
        return value instanceof Map<?, ?> sentinel ? sentinel : Map.of();
    }

    /**
     * Key prefix for all Redis keys written by this store.
     *
     * @return Key prefix (default: {@code robin:conn:}).
     */
    public String getKeyPrefix() {
        Object value = map.get("keyPrefix");
        return value instanceof String ? (String) value : "robin:conn:";
    }

    /**
     * Maximum total connections in the Jedis connection pool.
     *
     * @return Pool size (default: {@code 10}).
     */
    public int getPoolMaxTotal() {
        Object value = map.get("poolMaxTotal");
        return value instanceof Number ? ((Number) value).intValue() : 10;
    }

    /**
     * TTL in seconds applied to Redis keys to prevent unbounded growth.
     *
     * @return TTL seconds (default: {@code 600}).
     */
    public int getKeyTtlSeconds() {
        Object value = map.get("keyTtlSeconds");
        return value instanceof Number ? ((Number) value).intValue() : 600;
    }

    /**
     * How long a shared concurrency slot is held without renewal, such as after its node stops.
     * The node renews the slots it holds every third of this time.
     *
     * @return Lease seconds (default: {@code 60}).
     */
    public int getLeaseSeconds() {
        Object value = map.get("leaseSeconds");
        return value instanceof Number ? Math.max(3, ((Number) value).intValue()) : 60;
    }

    /**
     * How long each step of a Redis call may take: the wait for a pooled connection, connecting,
     * and each reply.
     *
     * @return Timeout milliseconds (default: {@code 500}, minimum {@code 50}).
     */
    public int getTimeoutMillis() {
        Object value = map.get("timeoutMillis");
        return value instanceof Number ? Math.max(50, ((Number) value).intValue()) : 500;
    }

    /**
     * How long calls fail at once, using process-local limits, after Redis was found unavailable.
     *
     * @return Retry seconds (default: {@code 5}, minimum {@code 1}).
     */
    public int getRetrySeconds() {
        Object value = map.get("retrySeconds");
        return value instanceof Number ? Math.max(1, ((Number) value).intValue()) : 5;
    }
}
