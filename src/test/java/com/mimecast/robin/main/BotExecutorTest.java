package com.mimecast.robin.main;

import com.mimecast.robin.config.server.BotConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Isolated // Replaces the bot slots.
class BotExecutorTest {

    @Test
    void aQueueSizeMeantAsUnboundedStillLeavesRoom() {
        assertTrue(Server.newBotSlots(new BotConfig(Map.of("queueSize", (long) Integer.MAX_VALUE))).tryAcquire());
    }

    @Test
    void reservesRoomForThreadsAndQueueAndCountsRefusals() {
        Semaphore previous = Server.botSlots;
        BotConfig config = new BotConfig(Map.of("threads", 1L, "queueSize", 1L));
        Server.botSlots = Server.newBotSlots(config);
        try {
            assertTrue(Server.reserveBotSlot());
            assertTrue(Server.reserveBotSlot());
            long rejected = Server.getBotRejections();
            assertFalse(Server.reserveBotSlot());
            assertEquals(rejected + 1, Server.getBotRejections());

            Server.releaseBotSlot();
            assertTrue(Server.reserveBotSlot());
        } finally {
            Server.botSlots = previous;
        }
    }

    @Test
    void shutdownLetsWaitingBatchesFinishWithinTheGrace() throws Exception {
        ThreadPoolExecutor executor = Server.newBotExecutor(new BotConfig(Map.of("threads", 1L)));
        AtomicInteger done = new AtomicInteger();
        for (int i = 0; i < 3; i++) {
            executor.submit(() -> {
                Thread.sleep(50);
                return done.incrementAndGet();
            });
        }
        assertEquals(0, Server.shutdownBotExecutor(executor, 5));
        assertEquals(3, done.get());
    }

    @Test
    void shutdownDropsBatchesStillWaitingAfterTheGrace() throws Exception {
        ThreadPoolExecutor executor = Server.newBotExecutor(new BotConfig(Map.of("threads", 1L)));
        CountDownLatch started = new CountDownLatch(1);
        executor.submit(() -> {
            started.countDown();
            new CountDownLatch(1).await();
            return null;
        });
        executor.submit(() -> { });
        executor.submit(() -> { });
        assertTrue(started.await(5, TimeUnit.SECONDS));
        assertEquals(2, Server.shutdownBotExecutor(executor, 0));
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
    }

    @Test
    void usesDefaultsWithoutConfiguration() {
        ThreadPoolExecutor executor = Server.newBotExecutor(new BotConfig());
        try {
            assertEquals(BotConfig.DEFAULT_THREADS, executor.getMaximumPoolSize());
            assertEquals(BotConfig.DEFAULT_SHUTDOWN_GRACE_SECONDS, new BotConfig().getShutdownGraceSeconds());
        } finally {
            executor.shutdown();
        }
    }
}
