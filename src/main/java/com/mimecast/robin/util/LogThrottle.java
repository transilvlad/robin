package com.mimecast.robin.util;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Limits how often a recurring failure is logged, so an outage logs once an hour rather than once a connection
 * or message.
 * <p>Each failure is named by a key, such as a server and the kind of failure. A key is kept only for the hour
 * after it was last logged, so those of servers that went away do not stay.
 */
public final class LogThrottle {

    /**
     * How often each failure is logged.
     */
    static final long INTERVAL_NANOS = TimeUnit.HOURS.toNanos(1);

    // When each failure may be logged again, as System.nanoTime().
    private static final Map<String, Long> DUE_AT = new ConcurrentHashMap<>();

    private LogThrottle() {
        throw new IllegalStateException("Static class");
    }

    /**
     * Tells whether a failure is to be logged now.
     *
     * @param key A server, or another source of the failure, and the kind of failure.
     * @return True when that failure was not logged within the last hour.
     */
    public static boolean due(String key) {
        return due(key, System.nanoTime());
    }

    /**
     * Tells whether a failure is to be logged at the given time.
     *
     * @param key A server, or another source of the failure, and the kind of failure.
     * @param now Current {@link System#nanoTime()}.
     * @return True when that failure was not logged within the hour before.
     */
    static boolean due(String key, long now) {
        boolean[] due = {false};
        DUE_AT.compute(key, (k, at) -> {
            if (at != null && at - now > 0) {
                return at;
            }
            due[0] = true;
            return now + INTERVAL_NANOS;
        });
        if (due[0]) {
            DUE_AT.values().removeIf(at -> at - now <= 0);
        }
        return due[0];
    }

    /**
     * Tells whether a failure is kept, logged within the last hour.
     *
     * @param key A server, or another source of the failure, and the kind of failure.
     * @return True if kept.
     */
    static boolean kept(String key) {
        return DUE_AT.containsKey(key);
    }
}
