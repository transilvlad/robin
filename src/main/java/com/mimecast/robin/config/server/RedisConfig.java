package com.mimecast.robin.config.server;

import com.mimecast.robin.config.BasicConfig;

import java.util.List;
import java.util.Map;

/**
 * How Robin reaches a Redis: directly or through Redis Sentinel, as an ACL user, over TLS.
 *
 * <p>Read from the {@code distributedRate} configuration and from the queue's {@code queueRedis}.
 * <p>Out-of-bounds pool and timeout settings are refused when the configuration loads.
 */
public class RedisConfig extends BasicConfig {
    private final int defaultTimeoutMillis;

    /**
     * Constructs a new RedisConfig instance, with a timeout of 2000 milliseconds by default.
     *
     * @param map Configuration map, or {@code null} for defaults.
     */
    public RedisConfig(Map<String, Object> map) {
        this(map, 2000);
    }

    /**
     * Constructs a new RedisConfig instance.
     *
     * @param map                  Configuration map, or {@code null} for defaults.
     * @param defaultTimeoutMillis Timeout when the map sets none.
     */
    protected RedisConfig(Map<String, Object> map, int defaultTimeoutMillis) {
        super(map);
        this.defaultTimeoutMillis = defaultTimeoutMillis;
    }

    /**
     * Redis host.
     *
     * @return Host string (default: {@code localhost}).
     */
    public String getHost() {
        return getStringProperty("host", "localhost");
    }

    /**
     * Redis port.
     *
     * @return Port number (default: {@code 6379}).
     */
    public int getPort() {
        return Math.toIntExact(getLongProperty("port", 6379, 1, 65535));
    }

    /**
     * Redis password.
     *
     * @return Password string, empty if not required.
     */
    public String getPassword() {
        return getStringProperty("password", "");
    }

    /**
     * Redis ACL user.
     *
     * @return User name, empty for the default user.
     */
    public String getUser() {
        return getStringProperty("user", "");
    }

    /**
     * Whether connections to Redis, and to its sentinels, use TLS.
     * <p>The server's certificate must be trusted by the JVM and name the host connected to.
     *
     * @return {@code true} for TLS (default: {@code false}).
     */
    public boolean isTls() {
        return getBooleanProperty("tls", false);
    }

    /**
     * Name of the master Redis Sentinel monitors, which turns Sentinel on.
     * <p>With Sentinel, {@code host} and {@code port} are not used: the sentinels give the
     * current master, and Robin follows it when they fail over.
     *
     * @return Master name, empty to connect to {@code host} and {@code port}.
     */
    public String getSentinelMaster() {
        return getStringProperty("sentinel.master", "").trim();
    }

    /**
     * Sentinels to ask for the master.
     *
     * @return {@code host:port} entries.
     */
    public List<String> getSentinelNodes() {
        List<?> nodes = new BasicConfig(getMapProperty("sentinel")).getListProperty("nodes");
        return nodes.stream().map(String::valueOf).map(String::trim).filter(node -> !node.isEmpty()).toList();
    }

    /**
     * ACL user for the sentinels.
     *
     * @return User name, empty for the default user.
     */
    public String getSentinelUser() {
        return getStringProperty("sentinel.user", "");
    }

    /**
     * Password for the sentinels.
     *
     * @return Password, empty if the sentinels require none.
     */
    public String getSentinelPassword() {
        return getStringProperty("sentinel.password", "");
    }

    /**
     * Maximum total connections in the Jedis connection pool.
     *
     * @return Pool size between 1 and 1000 (default: {@code 10}).
     */
    public int getPoolMaxTotal() {
        return Math.toIntExact(getLongProperty("poolMaxTotal", 10, 1, 1000));
    }

    /**
     * How long each step of a Redis call may take: the wait for a pooled connection, connecting,
     * and each reply.
     *
     * @return Timeout milliseconds between 50 and 30000.
     */
    public int getTimeoutMillis() {
        return Math.toIntExact(getLongProperty("timeoutMillis", defaultTimeoutMillis, 50, 30000));
    }

    /**
     * Reads every setting, so that one of the wrong type or out of bounds is refused where the configuration
     * is checked, not when a connection is next made.
     *
     * @throws IllegalArgumentException If a setting is of the wrong type or out of bounds.
     */
    public void validate() {
        getHost();
        getPort();
        getUser();
        getPassword();
        isTls();
        getSentinelMaster();
        getSentinelNodes();
        getSentinelUser();
        getSentinelPassword();
        getPoolMaxTotal();
        getTimeoutMillis();
    }
}
