package com.mimecast.robin.util;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Limits how often a recurring failure is logged, so an outage logs once an interval rather than once a connection
 * or message.
 * <p>Each failure is named by a key, such as a server and the kind of failure. A key is kept only for the interval
 * after it was last logged, so those of servers that went away do not stay.
 */
public final class LogThrottle {

    private final long intervalNanos;
    private final LongSupplier clock;

    // When each failure may be logged again, on the clock.
    private final Map<String, Long> dueAt = new ConcurrentHashMap<>();

    /**
     * Logs each failure at most once an interval, by the {@link System#nanoTime()} clock.
     *
     * @param interval How often each failure is logged.
     */
    public LogThrottle(Duration interval) {
        this(interval, System::nanoTime);
    }

    /**
     * Logs each failure at most once an interval, by the given clock.
     *
     * @param interval How often each failure is logged.
     * @param clock    Monotonic clock in nanoseconds.
     */
    public LogThrottle(Duration interval, LongSupplier clock) {
        this.intervalNanos = interval.toNanos();
        this.clock = clock;
    }

    /**
     * Tells whether a failure is to be logged now.
     *
     * @param key A server, or another source of the failure, and the kind of failure.
     * @return True when that failure was not logged within the last interval.
     */
    public boolean due(String key) {
        long now = clock.getAsLong();
        boolean[] due = {false};
        dueAt.compute(key, (k, at) -> {
            if (at != null && at - now > 0) {
                return at;
            }
            due[0] = true;
            return now + intervalNanos;
        });
        if (due[0]) {
            dueAt.values().removeIf(at -> at - now <= 0);
        }
        return due[0];
    }

    /**
     * Forgets every failure logged, so each is logged again when it next happens.
     */
    public void clear() {
        dueAt.clear();
    }

    /**
     * Tells whether a failure is kept, logged within the last interval.
     *
     * @param key A server, or another source of the failure, and the kind of failure.
     * @return True if kept.
     */
    boolean kept(String key) {
        return dueAt.containsKey(key);
    }
}
