package com.mimecast.robin.smtp.security;

import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Unit tests for CommandRateCounter.
 */
class CommandRateCounterTest {

    @Test
    void countsCommandsWithinTheLastMinute() {
        AtomicLong now = new AtomicLong();
        CommandRateCounter counter = new CommandRateCounter(now::get);

        assertEquals(1, counter.record());
        now.addAndGet(TimeUnit.SECONDS.toNanos(30));
        assertEquals(2, counter.record());
        now.addAndGet(TimeUnit.SECONDS.toNanos(30));

        // The first command is now a minute old and falls out of the window.
        assertEquals(2, counter.record());
        now.addAndGet(TimeUnit.MINUTES.toNanos(2));
        assertEquals(1, counter.record());
    }

    @Test
    void countersAreIndependentPerConnection() {
        CommandRateCounter first = new CommandRateCounter();
        CommandRateCounter second = new CommandRateCounter();

        for (int i = 0; i < 50; i++) {
            first.record();
        }

        assertEquals(1, second.record());
    }
}
