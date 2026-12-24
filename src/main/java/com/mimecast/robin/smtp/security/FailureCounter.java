package com.mimecast.robin.smtp.security;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Counts failures, such as failed logins, by key in a window that starts with a key's first failure.
 * <p>With a shared limit store the counts are shared by every node; while the store cannot be reached, and without
 * one, they are counted on this node. Keys may be made up by clients, so each node counts at most {@code capacity}
 * keys a window in the shared store, and the failures of further keys on its own, in a map that holds at most
 * {@code capacity} keys.
 */
public final class FailureCounter {
    private static final Logger log = LogManager.getLogger(FailureCounter.class);

    private final String prefix;
    private final LongSupplier clock;
    private final int capacity;
    private final Supplier<SharedLimitStore> shared;
    // Failures counted on this node, by key.
    private final Map<String, Window> local = new HashMap<>();
    // Keys whose failures this node counts in the shared store, by when it began this window.
    private final Map<String, Long> sharedKeys = new HashMap<>();
    // When keys counted on this node only may be logged again.
    private Long sharedKeysLogAt;

    private static final class Window {
        long started;
        long failures;

        Window(long started) {
            this.started = started;
        }
    }

    /**
     * Constructs a failure counter.
     *
     * @param prefix   Prefix of the shared counter names, such as {@code submission:failures:}.
     * @param clock    Clock in nanoseconds.
     * @param capacity Most keys counted on this node, and most keys a window this node counts in the shared store.
     * @param shared   Supplier of the shared limit store, or of null when there is none.
     */
    public FailureCounter(String prefix, LongSupplier clock, int capacity, Supplier<SharedLimitStore> shared) {
        if (prefix == null || clock == null || capacity < 2 || shared == null) {
            throw new IllegalArgumentException("Invalid failure counter");
        }
        this.prefix = prefix;
        this.clock = clock;
        this.capacity = capacity;
        this.shared = shared;
    }

    /**
     * Tells whether a key has fewer failures than a limit in its window.
     *
     * @param key         Key.
     * @param limit       Failures allowed.
     * @param windowNanos Window length.
     * @return True if below the limit.
     */
    public boolean below(String key, long limit, long windowNanos) {
        // Failures counted on this node: while the shared store was unavailable, or of keys it does not
        // count. The shared store has none of them, so they add to those it counts.
        long failures = localFailures(key, windowNanos);
        if (failures >= limit) return false;
        SharedLimitStore store = shared.get();
        if (store != null) {
            try {
                return store.count(prefix + key) < limit - failures;
            } catch (DistributedRedis.Unavailable e) {
                sharedUnavailable(e);
            }
        }
        return true;
    }

    /**
     * Tells whether a key has fewer failures than a limit among those counted on this node.
     *
     * @param key         Key.
     * @param limit       Failures allowed.
     * @param windowNanos Window length.
     * @return True if below the limit here.
     */
    public boolean belowLocally(String key, long limit, long windowNanos) {
        return localFailures(key, windowNanos) < limit;
    }

    /**
     * Gets the failures of a key in its window: those counted here and those in the shared store.
     *
     * @param key         Key.
     * @param windowNanos Window length.
     * @return Failures.
     */
    public long failures(String key, long windowNanos) {
        long failures = localFailures(key, windowNanos);
        SharedLimitStore store = shared.get();
        if (store != null) {
            try {
                failures += store.count(prefix + key);
            } catch (DistributedRedis.Unavailable e) {
                sharedUnavailable(e);
            }
        }
        return failures;
    }

    /**
     * Records a failure.
     *
     * @param key         Key.
     * @param windowNanos Window length.
     * @throws IllegalStateException If the key must be counted on this node and its map is full.
     */
    public void record(String key, long windowNanos) {
        SharedLimitStore store = shared.get();
        if (store != null && sharesFailures(key, windowNanos)) {
            try {
                store.charge(java.util.List.of(new SharedLimitStore.Charge(prefix + key, 1, 0)),
                        Math.max(1, TimeUnit.NANOSECONDS.toSeconds(windowNanos)));
                return;
            } catch (DistributedRedis.Unavailable e) {
                sharedUnavailable(e);
            }
        }
        recordLocally(key, windowNanos);
    }

    // The outage is logged once by the shared Redis client.
    private static void sharedUnavailable(DistributedRedis.Unavailable e) {
        log.debug("Failures are counted on this node while shared limits are unavailable: {}", e.getMessage());
    }

    private synchronized long localFailures(String key, long windowNanos) {
        Window window = local.get(key);
        return window == null || clock.getAsLong() - window.started >= windowNanos ? 0 : window.failures;
    }

    private synchronized void recordLocally(String key, long windowNanos) {
        long now = clock.getAsLong();
        Window window = local.get(key);
        if (window == null) {
            if (local.size() >= capacity) {
                local.values().removeIf(entry -> now - entry.started >= windowNanos);
            }
            if (local.size() >= capacity) throw new IllegalStateException("Failure tracking capacity exceeded");
            window = new Window(now);
            local.put(key, window);
        } else if (now - window.started >= windowNanos) {
            window.started = now;
            window.failures = 0;
        }
        if (window.failures < Long.MAX_VALUE) window.failures++;
    }

    /**
     * Decides whether a key's failures are counted in the shared store: at most {@code capacity} keys a window
     * from this node, so made-up keys cannot fill Redis.
     */
    private synchronized boolean sharesFailures(String key, long windowNanos) {
        long now = clock.getAsLong();
        Long began = sharedKeys.get(key);
        if (began != null && now - began < windowNanos) return true;
        if (began == null && sharedKeys.size() >= capacity) {
            sharedKeys.values().removeIf(since -> now - since >= windowNanos);
            if (sharedKeys.size() >= capacity) {
                if (sharedKeysLogAt == null || now - sharedKeysLogAt >= 0) {
                    sharedKeysLogAt = now + windowNanos;
                    log.warn("Failures for more than {} {}keys within {} seconds; further keys are counted "
                            + "on this node only", capacity, prefix, Math.max(1, TimeUnit.NANOSECONDS.toSeconds(windowNanos)));
                }
                return false;
            }
        }
        sharedKeys.put(key, now);
        return true;
    }
}
