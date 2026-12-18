package com.mimecast.robin.util;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FailoverOrderTest {

    @Test
    void aServerThatFailedIsTriedLastForAMinute() {
        AtomicLong now = new AtomicLong(1_000);
        FailoverOrder<String> order = new FailoverOrder<>(now::get);

        order.failed("b");
        assertEquals(List.of("a", "c", "b"), order.order(List.of("a", "b", "c")), "The others in their order");
        assertEquals(List.of("a", "c", "b"), order.spread(List.of("a", "b", "c")));
        assertEquals(List.of("c", "a", "b"), order.spread(List.of("a", "b", "c")), "Still spread over the others");

        now.addAndGet(FailoverOrder.FAILED_NANOS - 1);
        assertEquals(List.of("a", "c", "b"), order.order(List.of("a", "b", "c")));
        now.incrementAndGet();
        assertEquals(List.of("a", "b", "c"), order.order(List.of("a", "b", "c")), "In order again after a minute");
    }

    @Test
    void eachSpreadStartsFromTheNextServer() {
        FailoverOrder<String> order = new FailoverOrder<>(() -> 1_000);

        assertEquals(List.of("a", "b", "c"), order.spread(List.of("a", "b", "c")));
        assertEquals(List.of("b", "c", "a"), order.spread(List.of("a", "b", "c")));
        assertEquals(List.of("c", "a", "b"), order.spread(List.of("a", "b", "c")));
        assertEquals(List.of("a"), order.spread(List.of("a")), "One server is left as it is");
        assertEquals(List.of("a", "b", "c"), order.spread(List.of("a", "b", "c")), "Not moved by one server");
    }

    @Test
    void whenEveryServerFailedAllAreStillTried() {
        FailoverOrder<String> order = new FailoverOrder<>(() -> 1_000);

        order.failed("a");
        order.failed("b");
        assertEquals(List.of("a", "b"), order.spread(List.of("a", "b")));
        assertEquals(List.of("b", "a"), order.spread(List.of("a", "b")));
    }

    @Test
    void failingTellsWhetherTheServerWasTriedLastAlready() {
        AtomicLong now = new AtomicLong(1_000);
        FailoverOrder<String> order = new FailoverOrder<>(now::get);

        assertTrue(order.failed("a"));
        now.addAndGet(FailoverOrder.FAILED_NANOS / 2);
        assertFalse(order.failed("a"), "Still tried last");
        now.addAndGet(FailoverOrder.FAILED_NANOS);
        assertTrue(order.failed("a"), "Its minute was over");
    }

    @Test
    void eachServerHasAShareOfTheTimeToConnect() {
        assertEquals(30_000, FailoverOrder.connectTimeout(30_000, 1));
        assertEquals(10_000, FailoverOrder.connectTimeout(30_000, 3));
        assertEquals(1000, FailoverOrder.connectTimeout(30_000, 100), "At least a second each");
        assertEquals(500, FailoverOrder.connectTimeout(500, 2), "Never more than all have together");
        assertEquals(0, FailoverOrder.connectTimeout(0, 2), "No limit stays no limit");
    }

    @Test
    void marksWhoseMinuteIsOverAreDroppedWhenAnotherServerFails() {
        AtomicLong now = new AtomicLong(1_000);
        FailoverOrder<String> order = new FailoverOrder<>(now::get);
        order.failed("gone");
        now.addAndGet(FailoverOrder.FAILED_NANOS / 2);
        order.failed("recent");
        now.addAndGet(FailoverOrder.FAILED_NANOS / 2);

        order.failed("next");
        assertFalse(order.marked("gone"), "Not kept for a server the host name may not give again");
        assertTrue(order.marked("recent"));
    }
}
