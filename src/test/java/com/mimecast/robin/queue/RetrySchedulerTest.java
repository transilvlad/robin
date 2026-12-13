package com.mimecast.robin.queue;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.mimecast.robin.config.server.RetryConfig;
import org.junit.jupiter.api.Test;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class RetrySchedulerTest {

    @Test
    void productionPolicySpreadsRetriesAndDoesNotExhaustAttemptsBeforeItsDeliveryLifetime() throws Exception {
        var retry = productionRetry();
        assertTrue(retry.getMaxAgeSeconds() > 0);
        assertEquals(240, RetryScheduler.calculateDelay(retry, 1, 0));
        assertEquals(360, RetryScheduler.calculateDelay(retry, 1, 1));
        long earliestExpiry = 0;
        for (int attempt = 1; attempt <= retry.getTotalRetries(); attempt++) {
            int delay = RetryScheduler.calculateDelay(retry, attempt, 0);
            assertTrue(delay > 0 && delay <= retry.getMaxWaitSeconds());
            earliestExpiry += delay;
        }
        assertTrue(earliestExpiry >= retry.getMaxAgeSeconds(),
                "Even earliest jitter must leave enough retries for the configured delivery lifetime");
    }

    @Test
    void defaultPolicyMatchesTheProductionPolicy() throws Exception {
        var production = productionRetry();
        var defaults = new RetryConfig(Map.of());
        assertEquals(production.getTotalRetries(), defaults.getTotalRetries());
        assertEquals(production.getFirstWaitMinutes(), defaults.getFirstWaitMinutes());
        assertEquals(production.getGrowthFactor(), defaults.getGrowthFactor());
        assertEquals(production.getMaxWaitSeconds(), defaults.getMaxWaitSeconds());
        assertEquals(production.getJitterFraction(), defaults.getJitterFraction());
        assertEquals(production.getMaxAgeSeconds(), defaults.getMaxAgeSeconds());
    }

    @Test
    void defaultsGiveMailUpAtFiveDaysNotWhenRetriesRunOut() {
        var defaults = new RetryConfig(Map.of());
        assertEquals(432000, defaults.getMaxAgeSeconds());
        long earliestExpiry = 0;
        for (int attempt = 1; attempt <= defaults.getTotalRetries(); attempt++) {
            earliestExpiry += RetryScheduler.calculateDelay(defaults, attempt, 0);
        }
        assertTrue(earliestExpiry >= defaults.getMaxAgeSeconds(),
                "Even earliest jitter must leave enough retries for five days");
    }

    @Test
    void testFirstRetry() {
        int wait = RetryScheduler.getNextRetry(1);
        assertTrue(wait >= 240 && wait <= 360, "First retry should be 5 minutes give or take 20%");
    }

    @Test
    void testLastRetry() {
        var defaults = new RetryConfig(Map.of());
        assertEquals(3600, RetryScheduler.calculateDelay(defaults, 168, 0.5), "Later waits are capped at an hour");
        assertEquals(2880, RetryScheduler.calculateDelay(defaults, 168, 0));
    }

    @Test
    void testIncreasingWaitTimes() {
        var defaults = new RetryConfig(Map.of());
        int prev = RetryScheduler.calculateDelay(defaults, 1, 0.5);
        assertEquals(300, prev);
        for (int i = 2; i < 10; i++) {
            int current = RetryScheduler.calculateDelay(defaults, i, 0.5);
            assertTrue(current >= prev, "Wait time should not decrease");
            prev = current;
        }
    }

    @Test
    void testNoMoreRetriesAfterLimit() {
        assertEquals(-1, RetryScheduler.getNextRetry(169), "Should stop after 168 retries");
        assertEquals(-1, RetryScheduler.getNextRetry(500), "Should stop after 168 retries");
    }

    @Test
    void testZeroOrNegativeRetryCount() {
        // Defensive: negative values or 0 should behave like 1.
        var defaults = new RetryConfig(Map.of());
        assertEquals(300, RetryScheduler.calculateDelay(defaults, 0, 0.5), "Retry count 0 should return 5 minutes");
        assertEquals(300, RetryScheduler.calculateDelay(defaults, -1, 0.5),
                "Negative retry count should default to first wait");
        assertEquals(300, RetryScheduler.calculateDelay(defaults, Integer.MIN_VALUE, 0.5));
    }

    @Test
    void capsAfterJitterWithoutIntegerOverflowAndHasDeterministicBounds() {
        RetryConfig config = new RetryConfig(Map.of("firstWaitMinutes", 1L, "growthFactor", 2.0,
                "maxWaitSeconds", 3600L, "jitterFraction", 0.2, "totalRetries", 10000L));
        assertEquals(48, RetryScheduler.calculateDelay(config, 1, 0));
        assertEquals(72, RetryScheduler.calculateDelay(config, 1, 1));
        assertEquals(2880, RetryScheduler.calculateDelay(config, 10000, 0));
        assertEquals(3600, RetryScheduler.calculateDelay(config, 10000, 1));
    }

    @Test
    void rejectsInvalidBackoffRatherThanSchedulingImmediateRetryLoops() {
        for (Map<String, Object> values : java.util.List.<Map<String, Object>>of(
                Map.of("firstWaitMinutes", 0L), Map.of("growthFactor", Double.NaN),
                Map.of("maxWaitSeconds", 0L), Map.of("jitterFraction", 1.0), Map.of("maxAgeSeconds", -1L))) {
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                    () -> RetryScheduler.calculateDelay(new RetryConfig(values), 1, 0.5));
        }
    }

    private static RetryConfig productionRetry() throws Exception {
        Map<String, Object> values = new Gson().fromJson(
                Files.readString(Path.of(".suite/cfg-production/queue.json5")),
                new TypeToken<Map<String, Object>>() {}.getType());
        return new RetryConfig(new com.mimecast.robin.config.BasicConfig(values).getMapProperty("retry"));
    }
}
