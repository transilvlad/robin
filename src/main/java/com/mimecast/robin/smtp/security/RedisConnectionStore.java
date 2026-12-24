package com.mimecast.robin.smtp.security;

import com.mimecast.robin.config.server.DistributedRateConfig;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import redis.clients.jedis.Pipeline;
import redis.clients.jedis.exceptions.JedisDataException;
import redis.clients.jedis.params.ScanParams;
import redis.clients.jedis.resps.ScanResult;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Redis-backed implementation of {@link ConnectionStore}.
 *
 * <p>Stores connection state in Redis so that multiple Robin instances in a cluster
 * share connection counts and rate limits. All keys are prefixed with a configurable
 * string and expire after a configurable TTL to prevent unbounded growth.
 *
 * <p>Key layout:
 * <ul>
 *   <li>{@code {prefix}connections:{ip}} — HASH, a field per running node with that node's active
 *   connections from the IP</li>
 *   <li>{@code {prefix}node:{node}} — STRING, the node's heartbeat, expiring after
 *   {@code leaseSeconds} unless renewed</li>
 *   <li>{@code {prefix}history:{ip}} — SORTED SET of connection timestamps</li>
 * </ul>
 *
 * <p>A node's active counts are its own exact counts, written whole and re-written with every
 * heartbeat, so a write lost while Redis was unavailable does not leave a count wrong. Counts are
 * summed over the nodes whose heartbeat lives, so a node that stops stops counting once its
 * heartbeat expires.
 *
 * <p>Every count is also kept in process, and read from there while Redis is unavailable, so the
 * limits still hold, per node. A node counts at least its own connections when Redis answers too,
 * as Redis has none of them once it is back after it restarted empty.
 */
public class RedisConnectionStore implements ConnectionStore {
    private static final Logger log = LogManager.getLogger(RedisConnectionStore.class);

    // KEYS: a connections hash. ARGV: the heartbeat key prefix.
    // Sums the counts of nodes whose heartbeat lives and removes the others.
    private static final String SUM = """
            local total = 0
            local fields = redis.call('HGETALL', KEYS[1])
            for i = 1, #fields, 2 do
              if redis.call('EXISTS', ARGV[1] .. fields[i]) == 1 then
                total = total + tonumber(fields[i + 1])
              else
                redis.call('HDEL', KEYS[1], fields[i])
              end
            end
            return total""";

    private final DistributedRedis redis;
    private final LocalConnectionStore local = new LocalConnectionStore();
    private final String prefix;
    private final long ttlSeconds;
    private final long leaseSeconds;
    private final String node = UUID.randomUUID().toString();
    // IPs this node may have a count for in Redis, with the writes of their counts.
    private final Map<String, Writes> published = new ConcurrentHashMap<>();
    private final ScheduledExecutorService heartbeat;

    /**
     * Connects to the distributed rate limiting Redis.
     *
     * @param config Distributed rate limiting configuration.
     */
    public RedisConnectionStore(DistributedRateConfig config) {
        this(config, new DistributedRedis(config));
    }

    RedisConnectionStore(DistributedRateConfig config, DistributedRedis redis) {
        this.redis = redis;
        this.prefix = config.getKeyPrefix();
        this.ttlSeconds = config.getKeyTtlSeconds();
        this.leaseSeconds = config.getLeaseSeconds();
        this.heartbeat = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "connection-store-heartbeat");
            thread.setDaemon(true);
            return thread;
        });
        // The first heartbeat is written before any count, so no count is read without it.
        beat();
        long period = Math.max(1, leaseSeconds / 3);
        heartbeat.scheduleAtFixedRate(this::beat, period, period, TimeUnit.SECONDS);
        log.info("Redis connection store initialized: {}", redis.getAddress());
    }

    /**
     * The writes of an IP's counts by connections and disconnections: how many started, how many
     * have not returned yet, so not known to be stored before a later write, and whether any reached
     * a Redis connection, so Redis may hold a count of the IP.
     */
    private static final class Writes {
        long started;
        int running;
        boolean sent;
    }

    /**
     * Most times a count is written again because the IP's count changed while it was being written.
     */
    private static final int REWRITES = 3;

    @Override
    public void recordConnection(String ipAddress) {
        if (ipAddress == null) return;
        local.recordConnection(ipAddress);
        long now = Instant.now().getEpochSecond();
        write("recordConnection", ipAddress, pipeline -> {
            String historyKey = prefix + "history:" + ipAddress;
            pipeline.zadd(historyKey, (double) now, now + ":" + System.nanoTime());
            pipeline.expire(historyKey, ttlSeconds);
        });
    }

    @Override
    public void recordDisconnection(String ipAddress) {
        if (ipAddress == null) return;
        local.recordDisconnection(ipAddress);
        write("recordDisconnection", ipAddress, pipeline -> {
        });
    }

    /**
     * Writes an IP's counts, publishing the IP so the heartbeat writes them again.
     * <p>Writes of one IP by different threads are not stored in the order the counts were read in,
     * so each checks, once stored, that it wrote the count as it is now, and writes it again if not:
     * whichever is stored last leaves the right count.
     *
     * @param commands Further commands of the first write.
     */
    private void write(String operation, String ipAddress, java.util.function.Consumer<Pipeline> commands) {
        published.compute(ipAddress, (ip, writes) -> {
            Writes result = writes != null ? writes : new Writes();
            result.started++;
            result.running++;
            return result;
        });
        try {
            int[] written = new int[1];
            // With the heartbeat, which may be gone once Redis is back after it restarted or was unreachable
            // for longer than the lease: other nodes count none of this node's connections without it.
            boolean stored = update(operation, pipeline -> {
                sent(ipAddress);
                writeHeartbeat(pipeline);
                written[0] = writeCounts(pipeline, ipAddress);
                commands.accept(pipeline);
            });
            // Bounded, for an IP whose count never rests; the heartbeat writes the counts again too.
            for (int i = 0; i < REWRITES && stored && written[0] != local.getActiveConnections(ipAddress); i++) {
                stored = update(operation, pipeline -> {
                    writeHeartbeat(pipeline);
                    written[0] = writeCounts(pipeline, ipAddress);
                });
            }
        } finally {
            // An IP that came and went while no write reached Redis has no count there to correct,
            // and is not kept: Redis being unavailable must not make this node remember every client.
            published.computeIfPresent(ipAddress, (ip, writes) -> --writes.running == 0 && !writes.sent
                    && local.getActiveConnections(ip) == 0 ? null : writes);
        }
    }

    /**
     * Notes that commands with an IP's count are being sent to Redis, which may hold the count from now on.
     */
    private void sent(String ipAddress) {
        published.computeIfPresent(ipAddress, (ip, writes) -> {
            writes.sent = true;
            return writes;
        });
    }

    @Override
    public int getActiveConnections(String ipAddress) {
        if (ipAddress == null) return 0;
        try {
            // At least this node's own: Redis has none of them while this node's heartbeat is missing.
            return Math.max(sum(prefix + "connections:" + ipAddress), local.getActiveConnections(ipAddress));
        } catch (DistributedRedis.Unavailable e) {
            return local.getActiveConnections(ipAddress);
        }
    }

    @Override
    public int getNodeActiveConnections() {
        return local.getNodeActiveConnections();
    }

    @Override
    public int getRecentConnectionCount(String ipAddress, int windowSeconds) {
        if (ipAddress == null) return 0;
        // At least this node's own, which Redis has lost once it is back after it restarted. Reading
        // them also removes those older than the window from the history kept in process.
        int own = local.getRecentConnectionCount(ipAddress, windowSeconds);
        try {
            return Math.max(window(prefix + "history:" + ipAddress, windowSeconds), own);
        } catch (DistributedRedis.Unavailable e) {
            return own;
        }
    }

    @Override
    public void recordBytesTransferred(String ipAddress, long bytes) {
        // Bytes-transferred tracking is local-only; not shared across cluster.
        local.recordBytesTransferred(ipAddress, bytes);
    }

    @Override
    public void reset() {
        local.reset();
        published.clear();
        try {
            redis.call("reset", jedis -> {
                String cursor = "0";
                ScanParams scanParams = new ScanParams().match(prefix + "*").count(100);
                do {
                    ScanResult<String> result = jedis.scan(cursor, scanParams);
                    cursor = result.getCursor();
                    List<String> keys = result.getResult();
                    if (!keys.isEmpty()) {
                        jedis.del(keys.toArray(new String[0]));
                    }
                } while (!"0".equals(cursor));
                return null;
            });
        } catch (DistributedRedis.Unavailable e) {
            log.warn("Redis reset failed: {}", e.getMessage());
        }
        beat();
    }

    @Override
    public void shutdown() {
        heartbeat.shutdownNow();
        try {
            // Other nodes stop counting this node's connections at once.
            redis.call("shutdown", jedis -> jedis.del(prefix + "node:" + node));
        } catch (DistributedRedis.Unavailable e) {
            log.debug("Heartbeat not removed, it expires in {} seconds: {}", leaseSeconds, e.getMessage());
        }
        local.shutdown();
        redis.close();
        log.debug("Redis connection store closed");
    }

    /**
     * Renews this node's heartbeat and re-writes its counts, correcting any write that was lost.
     * <p>An IP whose count this heartbeat removed from Redis is no longer written, unless a write of
     * its counts was running meanwhile, as that may be stored after the removal; a connection
     * arriving later publishes it again.
     */
    synchronized void beat() {
        try {
            // IPs written with no connections and no write of theirs running, by the writes started.
            Map<String, Long> removed = new HashMap<>();
            boolean stored = update("heartbeat", pipeline -> {
                removed.clear();
                writeHeartbeat(pipeline);
                for (String ipAddress : Set.copyOf(published.keySet())) {
                    published.computeIfPresent(ipAddress, (ip, writes) -> {
                        if (writes.running == 0) removed.put(ip, writes.started);
                        writes.sent = true;
                        return writes;
                    });
                    // Read after the writes, as a connection is counted before its write starts.
                    if (writeCounts(pipeline, ipAddress) > 0) removed.remove(ipAddress);
                }
            });
            if (stored) {
                removed.forEach((ipAddress, started) -> published.computeIfPresent(ipAddress, (ip, writes) ->
                        writes.started == started && writes.running == 0 && local.getActiveConnections(ip) == 0
                                ? null : writes));
            }
        } catch (RuntimeException e) {
            // Redis being unavailable is handled by update; anything else is unexpected. Caught so
            // the heartbeat keeps running.
            log.error("Connection store heartbeat failed", e);
        }
    }

    /**
     * Writes this node's heartbeat, while which its counts are summed.
     */
    private void writeHeartbeat(Pipeline pipeline) {
        pipeline.setex(prefix + "node:" + node, leaseSeconds, "1");
    }

    /**
     * Writes this node's count for an IP, as it is now.
     *
     * @return The IP's count written.
     */
    private int writeCounts(Pipeline pipeline, String ipAddress) {
        String key = prefix + "connections:" + ipAddress;
        int active = local.getActiveConnections(ipAddress);
        if (active > 0) {
            pipeline.hset(key, node, Integer.toString(active));
            pipeline.expire(key, ttlSeconds);
        } else {
            pipeline.hdel(key, node);
        }
        return active;
    }

    /**
     * @return True if the commands were stored.
     */
    private boolean update(String operation, java.util.function.Consumer<Pipeline> commands) {
        try {
            redis.call(operation, jedis -> {
                Pipeline pipeline = jedis.pipelined();
                commands.accept(pipeline);
                for (Object reply : pipeline.syncAndReturnAll()) {
                    // A command Redis refuses, as when it is full or read-only, is answered, not thrown.
                    if (reply instanceof JedisDataException refused) {
                        throw refused;
                    }
                }
                return null;
            });
            return true;
        } catch (DistributedRedis.Unavailable e) {
            // Counted in process meanwhile; the next heartbeat writes the counts again.
            log.debug("Redis {} failed: {}", operation, e.getMessage());
            return false;
        }
    }

    private int sum(String key) {
        Object total = redis.call("count", jedis -> jedis.eval(SUM, List.of(key), List.of(prefix + "node:")));
        return Math.max(0, ((Number) total).intValue());
    }

    private int window(String key, int windowSeconds) {
        long cutoff = Instant.now().getEpochSecond() - windowSeconds;
        return redis.call("window", jedis -> {
            jedis.zremrangeByScore(key, "-inf", String.valueOf(cutoff - 1));
            return (int) jedis.zcard(key);
        });
    }
}
