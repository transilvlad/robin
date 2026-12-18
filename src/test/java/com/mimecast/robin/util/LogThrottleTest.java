package com.mimecast.robin.util;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LogThrottleTest {

    private static final long HOUR = Duration.ofHours(1).toNanos();

    @Test
    void eachFailureIsLoggedOnceAnInterval() {
        AtomicLong clock = new AtomicLong();
        LogThrottle throttle = new LogThrottle(Duration.ofHours(1), clock::get);

        assertTrue(throttle.due("refused"));
        clock.set(1);
        assertFalse(throttle.due("refused"));
        clock.set(HOUR - 1);
        assertFalse(throttle.due("refused"));
        assertTrue(throttle.due("failed"), "Another failure is logged on its own");
        clock.set(HOUR);
        assertTrue(throttle.due("refused"), "Again after the interval");
    }

    @Test
    void failuresNotLoggedForAnIntervalAreDroppedWhenAnotherIsLogged() {
        AtomicLong clock = new AtomicLong();
        LogThrottle throttle = new LogThrottle(Duration.ofHours(1), clock::get);
        throttle.due("gone");
        clock.set(HOUR / 2);
        throttle.due("recent");
        clock.set(HOUR);

        assertTrue(throttle.due("next"));
        assertFalse(throttle.kept("gone"), "Not kept for a server that may not fail again");
        assertTrue(throttle.kept("recent"));
    }

    @Test
    void clearedFailuresAreLoggedAgain() {
        LogThrottle throttle = new LogThrottle(Duration.ofMinutes(1));
        assertTrue(throttle.due("unavailable"));
        assertFalse(throttle.due("unavailable"));

        throttle.clear();

        assertTrue(throttle.due("unavailable"));
    }
}
