package com.mimecast.robin.queue;

import com.mimecast.robin.main.Config;
import com.mimecast.robin.smtp.security.DistributedRedis;
import com.mimecast.robin.smtp.security.SharedLimitStore;
import com.mimecast.robin.smtp.transaction.Transaction;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Nonblocking leases for queued destination work.
 * <p>With a shared limit store the leases are shared by every node; while the store cannot be
 * reached, and without one, they are process-local.
 * <p>A destination whose last delivery got no reply from its server, not even its greeting, such
 * as a connection or greeting timeout, is failing: one delivery at a time tries it, on each node, and the other
 * attempts are suspended without being tried, until a delivery gets a reply. So a destination that
 * is down holds one worker, not all of them, whatever the concurrency limit.
 */
final class DestinationConcurrency {
    private static final Logger log = LogManager.getLogger(DestinationConcurrency.class);

    private final int maximum;
    private final int deferSeconds;
    private final SharedLimitStore shared;
    private final Map<String, Integer> active = new HashMap<>();
    // Failing destinations, with their last delivery that got no reply.
    private final Map<String, Failure> failing = new HashMap<>();
    // Deliveries trying failing destinations.
    private final Map<String, Integer> probing = new HashMap<>();
    private long nextSweep;

    // A destination not tried for this long is no longer remembered as failing.
    static final long FAILING_MEMORY_SECONDS = 3600;
    private static final long SWEEP_SECONDS = 60;

    private record Failure(long since, String error) {}

    DestinationConcurrency(int maximum, int deferSeconds) {
        this(maximum, deferSeconds, null);
    }

    DestinationConcurrency(int maximum, int deferSeconds, SharedLimitStore shared) {
        if (maximum < 0 || deferSeconds <= 0) throw new IllegalArgumentException("Invalid destination concurrency limits");
        this.maximum = maximum;
        this.deferSeconds = deferSeconds;
        this.shared = shared;
    }

    static DestinationConcurrency fromConfig() {
        var config = Config.getServer().getQueue().getMap();
        return new DestinationConcurrency(integer(config, "maxConcurrentPerDestination", 0),
                integer(config, "destinationDeferSeconds", 5), SharedLimitStore.get());
    }

    private static int integer(Map<String, Object> config, String key, int fallback) {
        if (!config.containsKey(key)) return fallback;
        Object value = config.get(key);
        if (value == null) throw new IllegalArgumentException("Null destination limit: " + key);
        try {
            return new BigDecimal(value.toString()).intValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
            throw new IllegalArgumentException("Destination limit must be an exact integer: " + key, e);
        }
    }

    /**
     * Gets the temporary failure to record for an attempt that should be suspended, without being
     * tried, because its destination is failing and another delivery is already trying it.
     *
     * @return The reply to record, naming the destination's last error, or empty to try the attempt.
     */
    synchronized Optional<String> suspension(QueueItem<RelaySession> item, long now, long maximumAge) {
        if (isExpired(item, now, maximumAge) || item.getPayload() == null || item.getPayload().getSession() == null) {
            return Optional.empty();
        }
        for (String key : keys(item.getPayload())) {
            if (isFailing(key, now) && probing.getOrDefault(key, 0) > 0) {
                return Optional.of("451 4.4.1 Destination not responding: " + failing.get(key).error());
            }
        }
        return Optional.empty();
    }

    private boolean isFailing(String key, long now) {
        Failure failure = failing.get(key);
        if (failure != null && now - failure.since() >= FAILING_MEMORY_SECONDS) {
            failing.remove(key);
            return false;
        }
        return failure != null;
    }

    synchronized Optional<Lease> tryAcquire(QueueItem<RelaySession> item, long now, long maximumAge) {
        if (isExpired(item, now, maximumAge) || item.getPayload() == null || item.getPayload().getSession() == null) {
            return Optional.of(new Lease(Set.of(), Set.of(), Set.of(), null));
        }
        Set<String> keys = keys(item.getPayload());
        Set<String> probes = Set.copyOf(keys.stream().filter(key -> isFailing(key, now)).toList());
        if (maximum == 0) {
            return Optional.of(probe(keys, probes, Set.of(), null));
        }
        if (shared != null) {
            try {
                Map<String, Integer> slots = new HashMap<>();
                keys.forEach(key -> slots.put("destination:" + key, maximum));
                String leaseId = shared.acquire(slots);
                if (leaseId == null) return Optional.empty();
                // Counted here too, so this node's own limit holds its deliveries while Redis cannot be reached.
                keys.forEach(key -> active.merge(key, 1, Integer::sum));
                return Optional.of(probe(keys, probes, keys, leaseId));
            } catch (DistributedRedis.Unavailable e) {
                // The outage is logged once by the shared Redis client.
                log.debug("Destination concurrency is process-local while shared limits are unavailable: {}",
                        e.getMessage());
            }
        }
        if (keys.stream().anyMatch(key -> active.getOrDefault(key, 0) >= maximum)) return Optional.empty();
        keys.forEach(key -> active.merge(key, 1, Integer::sum));
        return Optional.of(probe(keys, probes, keys, null));
    }

    private Lease probe(Set<String> destinations, Set<String> probes, Set<String> held, String sharedLeaseId) {
        probes.forEach(key -> probing.merge(key, 1, Integer::sum));
        return new Lease(destinations, probes, held, sharedLeaseId);
    }

    /**
     * Records whether a delivery got a reply from its destination.
     * <p>A delivery that failed without a reply marks its destinations failing; any other outcome
     * means the server answered, and clears them.
     */
    private synchronized void record(Set<String> destinations, RelayQueueWorkResult result, long now) {
        QueueMutation<RelaySession> outcome = result != null ? result.mutation() : null;
        if (outcome == null || destinations.isEmpty()) {
            return;
        }
        boolean unanswered = unanswered(outcome);
        if (now >= nextSweep) {
            // Forget destinations no longer tried, such as dead domains mail stopped going to.
            failing.values().removeIf(failure -> now - failure.since() >= FAILING_MEMORY_SECONDS);
            nextSweep = now + SWEEP_SECONDS;
        }
        for (String key : destinations) {
            if (unanswered) {
                if (failing.put(key, new Failure(now, outcome.lastError())) == null) {
                    log.warn("Queue destination {} is not responding ({}); it is tried by one delivery at a time "
                            + "until one gets a reply, and other attempts wait for their next retry", key,
                            outcome.lastError());
                }
            } else if (failing.remove(key) != null) {
                log.info("Queue destination {} is responding again", key);
            }
        }
    }

    /**
     * Checks whether a delivery failed without its server replying at all.
     * <p>Its reason is a {@code 101} connection error and the session holds no reply, not even the
     * greeting: a connection error after the server replied, such as a reset or a read timeout
     * while sending a large message, says nothing about the destination being down.
     */
    private static boolean unanswered(QueueMutation<RelaySession> outcome) {
        if (outcome.type() == QueueMutationType.ACK || outcome.lastError() == null
                || !outcome.lastError().startsWith("101 ")) {
            return false;
        }
        RelaySession relay = outcome.item() != null ? outcome.item().getPayload() : null;
        return relay == null || relay.getSession() == null
                || relay.getSession().getSessionTransactionList().getTransactions().stream()
                .allMatch(Transaction::isError);
    }

    synchronized int failingDestinations() { return failing.size(); }

    static boolean isExpired(QueueItem<RelaySession> item, long now, long maximumAge) {
        return maximumAge > 0 && now - item.getCreatedAtEpochSeconds() >= maximumAge;
    }

    QueueMutation<RelaySession> defer(QueueItem<RelaySession> item, long now, long maximumAge, String reason) {
        long delay = deferSeconds;
        if (maximumAge > 0) {
            long remaining = maximumAge - Math.max(0, now - item.getCreatedAtEpochSeconds());
            if (remaining <= 0) throw new IllegalStateException("Expired queue item must be processed, not deferred");
            delay = Math.min(delay, remaining);
        }
        long due;
        try {
            due = Math.addExact(now, delay);
        } catch (ArithmeticException e) {
            due = Long.MAX_VALUE;
        }
        return QueueMutation.reschedule(item, due, reason);
    }

    private static Set<String> keys(RelaySession relay) {
        String protocol = relay.getProtocol() == null ? "" : relay.getProtocol().toLowerCase(Locale.ROOT);
        if (protocol.equals("dovecot-lda") || protocol.equals("stalwart-direct")) {
            return Set.of("local:" + protocol);
        }
        Set<String> keys = new LinkedHashSet<>();
        var hosts = relay.getSession().getMx();
        // Classification must not prevent legacy route errors reaching delivery/DSN handling.
        if (hosts == null) return Set.of("unresolved:" + protocol);
        for (String host : hosts) {
            if (host == null) {
                keys.add("unresolved:" + protocol);
                continue;
            }
            String normalized = host.trim().toLowerCase(Locale.ROOT);
            while (normalized.endsWith(".")) normalized = normalized.substring(0, normalized.length() - 1);
            keys.add(protocol.equals("mx") ? "mx-domain:" + normalized
                    : "endpoint:" + normalized + ":" + relay.getSession().getPort());
        }
        return keys.isEmpty() ? Set.of("unresolved:" + protocol) : Set.copyOf(keys);
    }

    synchronized int activeDestinations() { return active.size(); }

    final class Lease implements AutoCloseable {
        private final Set<String> destinations;
        private final Set<String> probes;
        private final Set<String> keys;
        private final String sharedLeaseId;
        private boolean closed;

        /**
         * @param destinations  Destinations the delivery goes to.
         * @param probes        Failing destinations the delivery tries.
         * @param keys          Process-local destinations held.
         * @param sharedLeaseId Shared lease held, or null.
         */
        private Lease(Set<String> destinations, Set<String> probes, Set<String> keys, String sharedLeaseId) {
            this.destinations = destinations;
            this.probes = probes;
            this.keys = keys;
            this.sharedLeaseId = sharedLeaseId;
        }

        /**
         * Records whether the delivery got a reply from its destination.
         */
        void record(RelayQueueWorkResult result, long now) {
            DestinationConcurrency.this.record(destinations, result, now);
        }

        @Override public void close() {
            synchronized (DestinationConcurrency.this) {
                if (closed) return;
                closed = true;
                for (String key : keys) {
                    active.computeIfPresent(key, (ignored, count) -> count == 1 ? null : count - 1);
                }
                for (String key : probes) {
                    probing.computeIfPresent(key, (ignored, count) -> count == 1 ? null : count - 1);
                }
            }
            if (sharedLeaseId != null) shared.release(sharedLeaseId);
        }
    }
}
