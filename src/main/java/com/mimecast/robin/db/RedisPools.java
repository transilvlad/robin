package com.mimecast.robin.db;

import com.mimecast.robin.config.server.RedisConfig;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisClientConfig;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;
import redis.clients.jedis.JedisSentinelPool;
import redis.clients.jedis.util.Pool;

import javax.net.ssl.SSLParameters;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Builds connection pools to a Redis, directly or through Redis Sentinel, as configured by {@link RedisConfig}.
 */
public final class RedisPools {

    /**
     * A Redis to connect to.
     *
     * @param pool    Makes a pool of connections to it. With Sentinel, making the pool asks the sentinels for
     *                the master, and the pool follows it when they fail over.
     * @param address Where it is, for messages.
     */
    public record Target(Supplier<Pool<Jedis>> pool, String address) {
    }

    private RedisPools() {
    }

    /**
     * Reads where a Redis is and how to connect to it.
     *
     * @param name       Configuration the settings come from, for messages.
     * @param config     The settings.
     * @param poolConfig Settings of the pool to make.
     * @return The Redis to connect to.
     * @throws IllegalArgumentException When a Sentinel master is set without sentinels.
     */
    public static Target target(String name, RedisConfig config, JedisPoolConfig poolConfig) {
        int timeout = config.getTimeoutMillis();
        JedisClientConfig client = clientConfig(timeout, config.getUser(), config.getPassword(), config.isTls());
        String master = config.getSentinelMaster();
        if (master.isEmpty()) {
            HostAndPort server = new HostAndPort(config.getHost(), config.getPort());
            return new Target(() -> new JedisPool(poolConfig, server, client), server.toString());
        }
        Set<HostAndPort> sentinels = new LinkedHashSet<>();
        for (String node : config.getSentinelNodes()) {
            sentinels.add(HostAndPort.from(node));
        }
        if (sentinels.isEmpty()) {
            throw new IllegalArgumentException(name + " sentinel.master needs sentinel.nodes");
        }
        JedisClientConfig sentinel = clientConfig(timeout, config.getSentinelUser(), config.getSentinelPassword(),
                config.isTls());
        return new Target(() -> new JedisSentinelPool(master, sentinels, poolConfig, client, sentinel),
                master + " through Sentinel " + sentinels);
    }

    /**
     * Builds the settings of a pool of connections to a Redis.
     * <p>The pool keeps as many idle connections as it may open, so under load connections are not
     * closed and opened again, each with its TLS and AUTH handshakes. A caller finding every
     * connection in use waits for one no longer than a reply may take.
     *
     * @param config The settings.
     * @return Pool settings, which callers may add to.
     */
    public static JedisPoolConfig poolConfig(RedisConfig config) {
        JedisPoolConfig poolConfig = new JedisPoolConfig();
        poolConfig.setMaxTotal(config.getPoolMaxTotal());
        poolConfig.setMaxIdle(config.getPoolMaxTotal());
        poolConfig.setMaxWait(Duration.ofMillis(config.getTimeoutMillis()));
        return poolConfig;
    }

    /**
     * Builds the settings of connections to Redis or its sentinels.
     *
     * @param timeoutMillis Connect and reply timeout.
     * @param user          ACL user, or empty for the default user.
     * @param password      Password, or empty for none.
     * @param tls           Whether to connect over TLS, checking the server's certificate names the host.
     * @return Connection settings.
     */
    public static JedisClientConfig clientConfig(int timeoutMillis, String user, String password, boolean tls) {
        DefaultJedisClientConfig.Builder client = DefaultJedisClientConfig.builder()
                .connectionTimeoutMillis(timeoutMillis)
                .socketTimeoutMillis(timeoutMillis)
                // RESP2, which Jedis falls back to anyway, warning on every connection when left to negotiate.
                .autoNegotiateProtocol(false);
        if (user != null && !user.isEmpty()) {
            client.user(user);
        }
        if (password != null && !password.isEmpty()) {
            client.password(password);
        }
        if (tls) {
            SSLParameters parameters = new SSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            client.ssl(true).sslParameters(parameters);
        }
        return client.build();
    }
}
