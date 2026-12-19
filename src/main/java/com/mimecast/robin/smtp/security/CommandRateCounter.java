package com.mimecast.robin.smtp.security;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Counts SMTP commands on one connection over a sliding one-minute window.
 * <p>Each connection owns its own counter, so clients sharing an IP address, such as
 * a large provider's outbound relays, do not share a command budget.
 * <p>This class is not thread-safe; a connection is served by a single thread.
 */
public class CommandRateCounter {
    private static final long WINDOW_NANOS = TimeUnit.MINUTES.toNanos(1);

    private final Deque<Long> timestamps = new ArrayDeque<>();
    private final LongSupplier clock;

    /**
     * Constructs a new CommandRateCounter using the system nano time clock.
     */
    public CommandRateCounter() {
        this(System::nanoTime);
    }

    /**
     * Constructs a new CommandRateCounter with the given clock.
     *
     * @param clock Monotonic clock in nanoseconds.
     */
    CommandRateCounter(LongSupplier clock) {
        this.clock = clock;
    }

    /**
     * Records a command and returns the number of commands in the last minute, including this one.
     *
     * @return Number of commands in the last minute.
     */
    public int record() {
        long now = clock.getAsLong();
        timestamps.addLast(now);
        while (now - timestamps.peekFirst() >= WINDOW_NANOS) {
            timestamps.pollFirst();
        }
        return timestamps.size();
    }
}
