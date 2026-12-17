package com.mimecast.robin.util;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LogThrottleTest {

    @Test
    void eachFailureIsLoggedOnceAnHour() {
        // Keys of their own, since the throttle is shared by everything that logs through it.
        String refused = "test " + UUID.randomUUID() + " refused";
        String failed = "test " + UUID.randomUUID() + " failed";
        long now = System.nanoTime();

        assertTrue(LogThrottle.due(refused, now));
        assertFalse(LogThrottle.due(refused, now + 1));
        assertFalse(LogThrottle.due(refused, now + LogThrottle.INTERVAL_NANOS - 1));
        assertTrue(LogThrottle.due(failed, now + 1), "Another failure is logged on its own");
        assertTrue(LogThrottle.due(refused, now + LogThrottle.INTERVAL_NANOS), "Again after an hour");
    }

    @Test
    void failuresNotLoggedForAnHourAreDroppedWhenAnotherIsLogged() {
        String gone = "test " + UUID.randomUUID() + " gone";
        String recent = "test " + UUID.randomUUID() + " recent";
        String next = "test " + UUID.randomUUID() + " next";
        long now = System.nanoTime();
        LogThrottle.due(gone, now - LogThrottle.INTERVAL_NANOS);
        LogThrottle.due(recent, now - LogThrottle.INTERVAL_NANOS / 2);

        assertTrue(LogThrottle.due(next, now));
        assertFalse(LogThrottle.kept(gone), "Not kept for a server that may not fail again");
        assertTrue(LogThrottle.kept(recent));
    }
}
