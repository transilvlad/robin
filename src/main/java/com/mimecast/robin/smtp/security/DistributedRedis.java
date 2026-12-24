package com.mimecast.robin.smtp.security;

import com.mimecast.robin.config.server.DistributedRateConfig;
import com.mimecast.robin.db.RedisPools;
import com.mimecast.robin.smtp.metrics.SmtpMetrics;
import com.mimecast.robin.util.LogThrottle;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPoolConfig;
import redis.clients.jedis.exceptions.JedisDataException;
import redis.clients.jedis.exceptions.JedisException;
import redis.clients.jedis.util.Pool;

import java.time.Duration;
import java.util.NoSuchElementException;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The distributed rate limiting Redis, as used by the stores that share limits between nodes.
 *
 * <p>Every step of a call is bounded by {@code timeoutMillis}: the wait for a pooled connection,
 * connecting, and each reply, so a slow Redis cannot hold SMTP threads for long. After a call
 * fails, calls fail at once for {@code retrySeconds} without touching Redis, so a Redis that is
 * down or hung costs callers nothing while they use process-local limits; then a single call
 * tries Redis again, and the others keep failing at once until it succeeds. Only that call ends
 * the outage: calls that were already running when it started do not.
 *
 * <p>A call Redis answers with an error, such as {@code WRONGTYPE}, a script error or {@code OOM},
 * fails alone too: Redis is reachable, so other calls go on using it. That is logged at most once a
 * minute.
 *
 * <p>A call that finds every pooled connection in use for {@code timeoutMillis} fails alone: Redis
 * answers, too slowly for the load, and the calls holding the connections find out if it does
 * not. That is logged at most once a minute, suggesting a larger {@code poolMaxTotal}. When more
 * calls than the pool has connections find none free within one {@code timeoutMillis}, Redis is
 * too slow for the load, and it is treated as unavailable, as when a call fails, so callers stop
 * waiting on it.
 *
 * <p>An outage is logged when it starts and when it ends, not on every call. Each call that tried
 * Redis and failed is counted in {@code robin_distributed_store_error_total}; the calls that fail at
 * once during an outage are not, so an outage adds about one every {@code retrySeconds}.
 *
 * <p>With Redis Sentinel, the pool asks the sentinels for the master and follows it when they fail
 * over. The pool is made by the first call, so sentinels that are all down are an outage like any
 * other, retried after {@code retrySeconds}, rather than stopping the node from starting. That call
 * makes it alone, as the probe, without holding the lock other calls take: they fail at once while
 * it waits on the sentinels, rather than queueing behind it.
 */
public class DistributedRedis implements AutoCloseable {
    private static final Logger log = LogManager.getLogger(DistributedRedis.class);

    /**
     * Thrown when Redis is unavailable, or was moments ago and is not being tried yet.
     */
    public static final class Unavailable extends RuntimeException {
        Unavailable(String operation, String reason, Throwable cause) {
            super("Distributed rate limiting " + operation + " unavailable: " + reason, cause);
        }
    }

    /**
     * A call made with a pooled connection.
     *
     * @param <T> Result type.
     */
    @FunctionalInterface
    public interface Call<T> {
        T apply(Jedis jedis) throws Exception;
    }

    private final Supplier<Pool<Jedis>> poolFactory;
    // Made by the probe, outside this lock; set under it.
    private Pool<Jedis> pool;
    private boolean closed;
    private final String address;
    private final int poolMaxTotal;
    private final int timeoutMillis;
    private final long timeoutNanos;
    private final long retryNanos;
    private final LongSupplier clock;

    // When the next call may try Redis, while it is unavailable.
    private boolean unavailable;
    private long retryAt;
    private boolean probing;
    // Calls that found no free pooled connection within a timeout of the first of them, since when.
    private int exhaustedCalls;
    private long exhaustedSince;
    // Logs a pool with no free connection, and a call Redis refused, once a minute.
    private final LogThrottle warningLog;

    /**
     * Connects to the distributed rate limiting Redis.
     *
     * @param config Distributed rate limiting configuration.
     */
    public DistributedRedis(DistributedRateConfig config) {
        this(config, System::nanoTime);
    }

    DistributedRedis(DistributedRateConfig config, LongSupplier clock) {
        JedisPoolConfig poolConfig = RedisPools.poolConfig(config);
        // Not checked on borrow: against a hung Redis each idle connection's check would wait out
        // the timeout in turn. A connection that fails a call is discarded instead.
        poolConfig.setTestOnBorrow(false);
        RedisPools.Target target = RedisPools.target("distributed-rate", config, poolConfig);
        this.poolFactory = target.pool();
        this.address = target.address();
        this.poolMaxTotal = config.getPoolMaxTotal();
        this.timeoutMillis = config.getTimeoutMillis();
        this.timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        this.retryNanos = TimeUnit.SECONDS.toNanos(config.getRetrySeconds());
        this.clock = clock;
        this.warningLog = new LogThrottle(Duration.ofMinutes(1), clock);
    }

    /**
     * Makes a call with a pooled connection.
     *
     * @param operation What the call does, for messages.
     * @param call      The call.
     * @return The call's result.
     * @throws Unavailable When Redis is unavailable or not being tried yet.
     */
    public <T> T call(String operation, Call<T> call) {
        boolean probe = startCall(operation);
        try (Jedis jedis = borrow(operation, probe)) {
            T result;
            try {
                result = call.apply(jedis);
            } catch (JedisDataException e) {
                // Redis answered, refusing this call, such as on a wrong key type, a script error or
                // out of memory: only this call falls back, and calls go on using Redis.
                succeeded(probe);
                SmtpMetrics.incrementDistributedStoreError();
                refused(operation, e);
                throw new Unavailable(operation, String.valueOf(e.getMessage()), e);
            }
            succeeded(probe);
            return result;
        } catch (Unavailable e) {
            throw e;
        } catch (Exception e) {
            SmtpMetrics.incrementDistributedStoreError();
            failed(e);
            throw new Unavailable(operation, String.valueOf(e.getMessage()), e);
        } finally {
            if (probe) {
                endProbe();
            }
        }
    }

    /**
     * Borrows a pooled connection.
     *
     * @param probe True for the one probe, which gets a new connection: those left idle in the pool
     *              since before the outage were closed if Redis restarted, and one of them would fail
     *              the probe though Redis answers again.
     * @throws Unavailable When every pooled connection stayed in use for the timeout.
     */
    private Jedis borrow(String operation, boolean probe) {
        try {
            Pool<Jedis> borrowed = pool(operation);
            if (probe) {
                borrowed.clear();
            }
            return borrowed.getResource();
        } catch (JedisException e) {
            if (!(e.getCause() instanceof NoSuchElementException)) {
                throw e;
            }
            SmtpMetrics.incrementDistributedStoreError();
            exhausted();
            throw new Unavailable(operation, "no pooled connection free within " + timeoutMillis + " ms", e);
        }
    }

    /**
     * Gets the pool, making it if there is none yet.
     * <p>Only the probe gets here without a pool, so one pool is made at a time. It is made outside
     * the lock, since with Sentinel that waits on each sentinel that does not answer.
     *
     * @throws JedisException When the sentinels cannot name a reachable master.
     * @throws Unavailable    When this was closed while making it.
     */
    private Pool<Jedis> pool(String operation) {
        synchronized (this) {
            if (pool != null) {
                return pool;
            }
        }
        Pool<Jedis> made = poolFactory.get();
        synchronized (this) {
            if (!closed) {
                pool = made;
                return made;
            }
        }
        made.close();
        throw new Unavailable(operation, "closed", null);
    }

    /**
     * @return The Redis used: its host and port, or its master's name and sentinels.
     */
    public String getAddress() {
        return address;
    }

    /**
     * @return True while calls fail at once because Redis was found unavailable.
     */
    public synchronized boolean isUnavailable() {
        return unavailable;
    }

    /**
     * Decides whether a call may try Redis.
     * <p>Until there is a pool, the call that makes it is the probe, and other calls fail at once
     * rather than wait for the sentinels.
     *
     * @return True when the call is the one probe: of an unavailable Redis, or making the pool.
     */
    private synchronized boolean startCall(String operation) {
        if (unavailable) {
            if (probing || clock.getAsLong() - retryAt < 0) {
                throw new Unavailable(operation, "Redis " + address + " is unavailable", null);
            }
        } else if (pool != null) {
            return false;
        } else if (probing) {
            throw new Unavailable(operation, "Redis " + address + " is being connected to", null);
        }
        probing = true;
        return true;
    }

    private synchronized void endProbe() {
        probing = false;
    }

    /**
     * @param probe True when the call is the one probe, which alone ends an outage.
     */
    private synchronized void succeeded(boolean probe) {
        if (unavailable && probe) {
            unavailable = false;
            log.info("Distributed rate limiting Redis {} is available again; limits are shared", address);
        }
    }

    private synchronized void exhausted() {
        long now = clock.getAsLong();
        if (exhaustedCalls == 0 || now - exhaustedSince > timeoutNanos) {
            exhaustedCalls = 0;
            exhaustedSince = now;
        }
        if (++exhaustedCalls > poolMaxTotal) {
            exhaustedCalls = 0;
            unavailable("more calls than its " + poolMaxTotal + " pooled connections found none free within "
                    + timeoutMillis + " ms");
            return;
        }
        if (warningLog.due("exhausted")) {
            log.warn("Distributed rate limiting Redis {} had no free pooled connection within {} ms; calls that find "
                    + "none use process-local limits. Consider raising poolMaxTotal ({})", address, timeoutMillis,
                    poolMaxTotal);
        }
    }

    private synchronized void refused(String operation, JedisDataException e) {
        if (warningLog.due("refused")) {
            log.warn("Distributed rate limiting Redis {} refused {}; that call uses process-local limits: {}",
                    address, operation, e.getMessage());
        }
    }

    private synchronized void failed(Exception e) {
        unavailable(e.getMessage());
    }

    private synchronized void unavailable(String reason) {
        retryAt = clock.getAsLong() + retryNanos;
        if (!unavailable) {
            unavailable = true;
            log.warn("Distributed rate limiting Redis {} is unavailable; limits are process-local, retrying every {} seconds: {}",
                    address, TimeUnit.NANOSECONDS.toSeconds(retryNanos), reason);
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        if (pool != null) {
            pool.close();
        }
    }
}
