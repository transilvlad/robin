package com.mimecast.robin.smtp.security;

import com.mimecast.robin.config.server.DistributedRateConfig;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Lease renewal against a Redis that takes a while to answer, as seen by the calls made to it.
 */
class SharedLimitStoreRenewalTest {
    private final DistributedRateConfig config = new DistributedRateConfig(Map.of("enabled", true,
            "host", "127.0.0.1", "port", 1, "leaseSeconds", 60));
    private final List<String> calls = new CopyOnWriteArrayList<>();
    private final CountDownLatch renewing = new CountDownLatch(1);
    private final CountDownLatch answer = new CountDownLatch(1);
    private volatile boolean holdRenewal;

    // Answers every script with success, holding a renewal until told to answer when asked to.
    private final DistributedRedis redis = new DistributedRedis(config) {
        @Override
        @SuppressWarnings("unchecked")
        public <T> T call(String operation, Call<T> call) {
            calls.add(operation);
            if (operation.equals("renew") && holdRenewal) {
                renewing.countDown();
                try {
                    assertTrue(answer.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return (T) Long.valueOf(1);
        }
    };

    @Test
    void everyLeaseIsRenewedInOneCall() {
        try (SharedLimitStore store = new SharedLimitStore(config, redis)) {
            for (int i = 0; i < 600; i++) {
                assertNotNull(store.acquire(Map.of("destination:example.com", 1000)));
            }
            calls.clear();
            store.renewLeases();
            assertEquals(List.of("renew"), calls);
        }
    }

    @Test
    void aLeaseReleasedWhileItIsRenewedIsFreedAgainAfterTheRenewal() throws Exception {
        try (SharedLimitStore store = new SharedLimitStore(config, redis);
             var executor = Executors.newSingleThreadExecutor()) {
            String released = store.acquire(Map.of("destination:example.com", 10));
            store.acquire(Map.of("destination:example.com", 10));
            holdRenewal = true;
            calls.clear();
            var renewal = executor.submit(store::renewLeases);
            assertTrue(renewing.await(5, TimeUnit.SECONDS));

            // Freed while the renewal, which may restore it, is on its way.
            store.release(released);
            answer.countDown();
            renewal.get(5, TimeUnit.SECONDS);

            assertEquals(List.of("renew", "release", "release"), calls, "Freed again once the renewal is stored");
        }
    }
}
