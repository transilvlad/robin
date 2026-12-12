package com.mimecast.robin.smtp.security;

import com.mimecast.robin.config.server.DistributedRateConfig;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Limits shared by every Robin node through the distributed rate limiting Redis.
 *
 * <p>Holds two kinds of state, each changed by one atomic script that reads the time from Redis,
 * so the nodes' clocks do not matter:
 * <ul>
 *   <li>Window counters: {@code {prefix}limit:{name}} — STRING, created by the first charge and
 *   expiring with its window, so a window starts at its first use.</li>
 *   <li>Slots: {@code {prefix}slot:{name}} — SORTED SET of lease IDs scored by expiry. This store
 *   renews the leases it holds, so a node that stops frees its slots once their leases expire.</li>
 * </ul>
 *
 * <p>Every operation throws {@link DistributedRedis.Unavailable} when Redis cannot be reached, at
 * once while it is known to be down, so callers can fall back to process-local limits instead of
 * dropping them or waiting.
 */
public class SharedLimitStore implements AutoCloseable {
    private static final Logger log = LogManager.getLogger(SharedLimitStore.class);

    private static volatile SharedLimitStore instance;

    // KEYS: counters. ARGV: window seconds, then an amount and a maximum per counter (0 = no maximum).
    // Charges every counter, or none when one would pass its maximum.
    private static final String CHARGE = """
            for i = 1, #KEYS do
              local maximum = tonumber(ARGV[i * 2 + 1])
              local used = tonumber(redis.call('GET', KEYS[i]) or '0')
              if maximum > 0 and tonumber(ARGV[i * 2]) > maximum - used then return 0 end
            end
            for i = 1, #KEYS do
              redis.call('INCRBY', KEYS[i], ARGV[i * 2])
              if redis.call('TTL', KEYS[i]) < 0 then redis.call('EXPIRE', KEYS[i], ARGV[1]) end
            end
            return 1""";

    // KEYS: counters. ARGV: amount. Takes the amount back, never below zero. A refund after its
    // window ended takes it from the next window, if that has started, which gains at most the refund.
    private static final String REFUND = """
            for i = 1, #KEYS do
              local used = tonumber(redis.call('GET', KEYS[i]) or '0')
              if used > 0 then redis.call('DECRBY', KEYS[i], math.min(used, tonumber(ARGV[1]))) end
            end
            return 1""";

    // KEYS: slot sets. ARGV: lease ID, lease seconds, then a maximum per set.
    // Takes a slot in every set, or none when one is full; a lease already holding a slot keeps it.
    private static final String ACQUIRE = """
            local now = tonumber(redis.call('TIME')[1])
            for i = 1, #KEYS do
              redis.call('ZREMRANGEBYSCORE', KEYS[i], '-inf', now)
              if not redis.call('ZSCORE', KEYS[i], ARGV[1])
                  and redis.call('ZCARD', KEYS[i]) >= tonumber(ARGV[i + 2]) then return 0 end
            end
            for i = 1, #KEYS do
              redis.call('ZADD', KEYS[i], now + tonumber(ARGV[2]), ARGV[1])
              redis.call('EXPIRE', KEYS[i], ARGV[2])
            end
            return 1""";

    // KEYS: slot sets of every lease, lease by lease. ARGV: lease seconds, then each lease's ID and
    // how many of the sets are its own. Extends each lease, or restores it where it expired, since a
    // lease is renewed only while it is held; a set may then pass its maximum until leases taken
    // meanwhile are released.
    private static final String RENEW = """
            local now = tonumber(redis.call('TIME')[1])
            local key = 1
            for i = 2, #ARGV, 2 do
              for j = 1, tonumber(ARGV[i + 1]) do
                redis.call('ZADD', KEYS[key], now + tonumber(ARGV[1]), ARGV[i])
                redis.call('EXPIRE', KEYS[key], ARGV[1])
                key = key + 1
              end
            end
            return 1""";

    private final DistributedRedis redis;
    private final String prefix;
    private final long leaseSeconds;
    private final Map<String, List<String>> leases = new ConcurrentHashMap<>();
    private final ScheduledExecutorService renewer;

    /**
     * Connects to the distributed rate limiting Redis.
     *
     * @param config Distributed rate limiting configuration.
     */
    public SharedLimitStore(DistributedRateConfig config) {
        this(config, new DistributedRedis(config));
    }

    SharedLimitStore(DistributedRateConfig config, DistributedRedis redis) {
        this.redis = redis;
        this.prefix = config.getKeyPrefix();
        this.leaseSeconds = config.getLeaseSeconds();
        this.renewer = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "shared-limit-renewer");
            thread.setDaemon(true);
            return thread;
        });
        long period = Math.max(1, leaseSeconds / 3);
        renewer.scheduleAtFixedRate(this::renewLeases, period, period, TimeUnit.SECONDS);
        log.info("Shared limits use Redis {}:{}", config.getHost(), config.getPort());
    }

    /**
     * Uses Redis for shared limits when distributed rate limiting is enabled.
     *
     * @param config Distributed rate limiting configuration.
     */
    public static synchronized void configure(DistributedRateConfig config) {
        if (instance != null) {
            instance.close();
            instance = null;
        }
        if (config != null && config.isEnabled()) {
            instance = new SharedLimitStore(config);
        }
    }

    /**
     * @return The shared store, or null when limits are process-local.
     */
    public static SharedLimitStore get() {
        return instance;
    }

    /**
     * An amount charged to a window counter.
     *
     * @param name    Counter name.
     * @param amount  Amount to add.
     * @param maximum Largest total the counter may reach, or 0 for none.
     */
    public record Charge(String name, long amount, long maximum) {
    }

    /**
     * Charges every counter, or none when one would pass its maximum.
     *
     * @param windowSeconds How long a counter lasts from its first charge.
     * @return True when charged.
     */
    public boolean charge(List<Charge> charges, long windowSeconds) {
        List<String> keys = new ArrayList<>();
        List<String> args = new ArrayList<>(List.of(Long.toString(windowSeconds)));
        for (Charge charge : charges) {
            keys.add(prefix + "limit:" + charge.name());
            args.add(Long.toString(charge.amount()));
            args.add(Long.toString(charge.maximum()));
        }
        return Long.valueOf(1).equals(eval("charge", CHARGE, keys, args));
    }

    /**
     * Takes an amount back from counters still in their window, never below zero.
     *
     * @param names  Counter names.
     * @param amount Amount to take back.
     */
    public void refund(List<String> names, long amount) {
        List<String> keys = new ArrayList<>();
        for (String name : names) {
            keys.add(prefix + "limit:" + name);
        }
        eval("refund", REFUND, keys, List.of(Long.toString(amount)));
    }

    /**
     * @return A window counter's total, 0 when it has not been charged in its window.
     */
    public long count(String name) {
        String value = redis.call("count", jedis -> jedis.get(prefix + "limit:" + name));
        return value == null ? 0 : Long.parseLong(value);
    }

    /**
     * Takes a slot in every named set, or none when one already holds its maximum.
     * <p>The lease is renewed until it is released.
     *
     * @param maxima Largest number of slots in each set, by set name.
     * @return The lease ID, or null when a set is full.
     */
    public String acquire(Map<String, Integer> maxima) {
        String leaseId = UUID.randomUUID().toString();
        List<String> keys = new ArrayList<>();
        List<String> args = new ArrayList<>(List.of(leaseId, Long.toString(leaseSeconds)));
        maxima.forEach((name, maximum) -> {
            keys.add(prefix + "slot:" + name);
            args.add(Integer.toString(maximum));
        });
        if (!Long.valueOf(1).equals(eval("acquire", ACQUIRE, keys, args))) {
            return null;
        }
        leases.put(leaseId, keys);
        return leaseId;
    }

    /**
     * Frees a lease's slots. A lease that cannot be freed now expires on its own.
     */
    public void release(String leaseId) {
        List<String> keys = leases.remove(leaseId);
        if (keys != null) {
            free(leaseId, keys);
        }
    }

    private void free(String leaseId, List<String> keys) {
        try {
            redis.call("release", jedis -> {
                for (String key : keys) {
                    jedis.zrem(key, leaseId);
                }
                return null;
            });
        } catch (DistributedRedis.Unavailable e) {
            log.debug("Shared limit slots not released, they expire in {} seconds: {}", leaseSeconds, e.getMessage());
        }
    }

    /**
     * Extends every lease this store holds, and restores any that expired while Redis was
     * unavailable, since their sessions and deliveries still run.
     * <p>All are renewed in one call, so renewing takes one reply however many leases there are. A
     * lease released meanwhile may be restored after its release freed its slots, so its slots are
     * freed again.
     */
    void renewLeases() {
        Map<String, List<String>> held = Map.copyOf(leases);
        if (held.isEmpty()) {
            return;
        }
        List<String> keys = new ArrayList<>();
        List<String> args = new ArrayList<>(List.of(Long.toString(leaseSeconds)));
        held.forEach((leaseId, sets) -> {
            keys.addAll(sets);
            args.add(leaseId);
            args.add(Integer.toString(sets.size()));
        });
        try {
            eval("renew", RENEW, keys, args);
        } catch (DistributedRedis.Unavailable e) {
            log.debug("Shared limit leases not renewed: {}", e.getMessage());
            return;
        }
        held.forEach((leaseId, sets) -> {
            if (!leases.containsKey(leaseId)) {
                free(leaseId, sets);
            }
        });
    }

    private Object eval(String operation, String script, List<String> keys, List<String> args) {
        return redis.call(operation, jedis -> jedis.eval(script, keys, args));
    }

    @Override
    public void close() {
        renewer.shutdownNow();
        List.copyOf(leases.keySet()).forEach(this::release);
        redis.close();
    }
}
