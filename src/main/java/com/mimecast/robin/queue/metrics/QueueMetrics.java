package com.mimecast.robin.queue.metrics;

import com.mimecast.robin.metrics.MetricsRegistry;
import com.mimecast.robin.queue.QueueItemState;
import com.mimecast.robin.queue.QueueOwnerCount;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Relay queue Micrometer metrics.
 *
 * <p>Counts the claims and outcomes the dispatcher loses or gives up, and gauges the queue rows
 * each node owns and the ID of the queue, which nodes sharing it report alike.
 * <p>Uses a composite registry to write metrics to both Prometheus and Graphite simultaneously.
 */
public final class QueueMetrics {
    private static final Logger log = LogManager.getLogger(QueueMetrics.class);

    /**
     * Node tag of rows no node owns.
     */
    public static final String UNOWNED_NODE = "none";

    private static final String ROWS = "robin.queue.rows";
    private static final String INFO = "robin.queue.info";

    /**
     * Counted queue events.
     */
    private enum Event {
        DISCARDED_OUTCOMES("robin.queue.outcome.discarded", "Number of delivery outcomes the queue did not apply"),
        LOST_CLAIMS("robin.queue.claim.lost", "Number of queue claims that expired during delivery"),
        OVERDUE_DELIVERIES("robin.queue.delivery.overdue", "Number of deliveries that ran too long to keep their claim"),
        SUSPENDED_DELIVERIES("robin.queue.delivery.suspended",
                "Number of delivery attempts not tried because their destination was not responding"),
        CLAIM_RENEWAL_ERRORS("robin.queue.claim.renewal.error", "Number of queue claim extensions the backend failed"),
        RELEASED_CLAIMS("robin.queue.claim.released", "Number of expired queue claims released by housekeeping, and claims released at shutdown");

        private final String name;
        private final String description;

        Event(String name, String description) {
            this.name = name;
            this.description = description;
        }
    }

    // Gauge values by node and state, kept for the life of the process.
    private static final Map<List<String>, AtomicLong> rows = new ConcurrentHashMap<>();
    // ID of the queue last recorded.
    private static final AtomicReference<String> queueId = new AtomicReference<>();

    /**
     * Private constructor for utility class.
     */
    private QueueMetrics() {
    }

    /**
     * Initialize the counters with zero values.
     * <p>This should be called during application startup to ensure metrics appear in endpoints
     * even before the queue is used.
     */
    public static void initialize() {
        for (Event event : Event.values()) {
            increment(event, 0);
        }
    }

    /**
     * Count outcomes the queue did not apply, because their claim expired or the item was set aside.
     */
    public static void incrementDiscardedOutcomes(int count) {
        increment(Event.DISCARDED_OUTCOMES, count);
    }

    /**
     * Count a claim that expired while its item was being delivered.
     */
    public static void incrementLostClaim() {
        increment(Event.LOST_CLAIMS, 1);
    }

    /**
     * Count a delivery whose claim is no longer extended because it ran past the longest delivery allowed.
     */
    public static void incrementOverdueDelivery() {
        increment(Event.OVERDUE_DELIVERIES, 1);
    }

    /**
     * Count a delivery attempt not tried because its destination was not responding.
     */
    public static void incrementSuspendedDelivery() {
        increment(Event.SUSPENDED_DELIVERIES, 1);
    }

    /**
     * Count a claim extension that failed with a backend error.
     */
    public static void incrementClaimRenewalError() {
        increment(Event.CLAIM_RENEWAL_ERRORS, 1);
    }

    /**
     * Count expired claims released by housekeeping.
     */
    public static void incrementReleasedClaims(int count) {
        increment(Event.RELEASED_CLAIMS, count);
    }

    /**
     * Records the rows each node owns, by state.
     * <p>A state missing from the counts is recorded as zero. A node recorded before and missing now
     * is recorded as zero once, so its graph drops, and is then removed, so node IDs that change
     * on restart do not add series without end.
     *
     * @param counts Counts from {@code PersistentQueue.countByOwner()}.
     */
    public static void recordRows(List<QueueOwnerCount> counts) {
        try {
            MeterRegistry registry = MetricsRegistry.getCompositeRegistry();
            if (registry == null) {
                return;
            }

            Map<List<String>, Long> current = new HashMap<>();
            Set<String> present = new HashSet<>();
            for (QueueOwnerCount count : counts) {
                String node = count.ownerNode() != null ? count.ownerNode() : UNOWNED_NODE;
                present.add(node);
                for (QueueItemState state : QueueItemState.values()) {
                    current.merge(List.of(node, state.name().toLowerCase(Locale.ROOT)),
                            state == count.state() ? count.count() : 0L, Long::sum);
                }
            }
            Set<String> reportedAtZero = new HashSet<>();
            rows.forEach((key, value) -> {
                if (!present.contains(key.get(0)) && value.get() != 0) {
                    reportedAtZero.add(key.get(0));
                }
            });
            for (List<String> key : List.copyOf(rows.keySet())) {
                if (present.contains(key.get(0))) {
                    continue;
                }
                if (reportedAtZero.contains(key.get(0))) {
                    current.put(key, 0L);
                } else {
                    rows.remove(key);
                    Gauge gauge = registry.find(ROWS).tag("node", key.get(0)).tag("state", key.get(1)).gauge();
                    if (gauge != null) {
                        registry.remove(gauge);
                    }
                }
            }
            current.forEach((key, value) -> {
                AtomicLong gaugeValue = rows.computeIfAbsent(key, k -> new AtomicLong());
                gaugeValue.set(value);
                Gauge.builder(ROWS, gaugeValue, AtomicLong::get)
                        .description("Number of queue rows by owning node and state")
                        .tag("node", key.get(0))
                        .tag("state", key.get(1))
                        .strongReference(true)
                        .register(registry);
            });
        } catch (Exception e) {
            log.warn("Failed to record queue rows: {}", e.getMessage());
        }
    }

    /**
     * Records the ID of the queue as a gauge of 1 tagged with it, so the rows a node reports can be
     * matched to the queue they count: nodes reporting the same ID share a queue.
     * <p>A null ID, as when the queue could not be read, leaves the last one recorded; a new ID
     * replaces it.
     *
     * @param id Queue ID from {@code PersistentQueue.getQueueId()}.
     */
    public static void recordQueueId(String id) {
        if (id == null) {
            return;
        }
        try {
            MeterRegistry registry = MetricsRegistry.getCompositeRegistry();
            if (registry == null) {
                return;
            }
            String previous = queueId.getAndSet(id);
            if (previous != null && !previous.equals(id)) {
                Gauge gauge = registry.find(INFO).tag("queue", previous).gauge();
                if (gauge != null) {
                    registry.remove(gauge);
                }
            }
            Gauge.builder(INFO, () -> 1)
                    .description("Queue this node uses, tagged with its ID; nodes sharing a queue report the same ID")
                    .tag("queue", id)
                    .strongReference(true)
                    .register(registry);
        } catch (Exception e) {
            log.warn("Failed to record queue ID: {}", e.getMessage());
        }
    }

    private static void increment(Event event, double amount) {
        try {
            MeterRegistry registry = MetricsRegistry.getCompositeRegistry();
            if (registry == null) {
                return;
            }
            Counter.builder(event.name)
                    .description(event.description)
                    .register(registry)
                    .increment(amount);
        } catch (Exception e) {
            log.warn("Failed to increment {}: {}", event.name, e.getMessage());
        }
    }

    /**
     * Forget the recorded rows and queue ID (for testing purposes).
     */
    static void resetRows() {
        rows.clear();
        queueId.set(null);
    }
}
