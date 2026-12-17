package com.mimecast.robin.queue;

import com.mimecast.robin.config.ConfigLoader;
import com.mimecast.robin.main.Factories;
import com.mimecast.robin.smtp.session.Session;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * A stopping node stops its deliveries alongside its SMTP drain, and closes the queue only after it,
 * so mail the open sessions still receive goes into the queue the node was using.
 */
@Isolated // Runs the queue service and replaces the queue.
class RelayQueueServiceShutdownTest {
    private final AtomicInteger closed = new AtomicInteger();
    private final InMemoryQueueDatabase<RelaySession> database = new InMemoryQueueDatabase<>() {
        @Override
        public void close() {
            closed.incrementAndGet();
            super.close();
        }
    };

    @BeforeEach
    void setUp() throws Exception {
        ConfigLoader.load("src/test/resources/cfg/");
        PersistentQueue.getInstance().close();
        Factories.setQueueDatabase(() -> database);
    }

    @AfterEach
    void tearDown() {
        RelayQueueService.shutdown();
        Factories.setQueueDatabase(null);
    }

    @Test
    void mailReceivedWhileDeliveriesStopGoesIntoTheOpenQueue() {
        RelayQueueService.run();
        PersistentQueue<RelaySession> queue = PersistentQueue.getInstance();

        RelayQueueService.stopDeliveries();
        assertEquals(0, closed.get(), "The queue stays open while SMTP sessions drain");
        assertSame(queue, PersistentQueue.getInstance(), "Mail goes into the queue in use, not a reopened one");
        queue.enqueue(new RelaySession(new Session().setUID("drained")));
        assertEquals(1, database.size());

        RelayQueueService.stopDeliveries();
        RelayQueueService.shutdown();
        assertEquals(1, closed.get(), "The server closes the queue once, after the drain");
    }
}
