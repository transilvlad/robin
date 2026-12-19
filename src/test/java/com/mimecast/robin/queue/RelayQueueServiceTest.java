package com.mimecast.robin.queue;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

// The node ID warning last logged is kept for the process.
@Isolated
class RelayQueueServiceTest {

    @Test
    void calculateClaimBudgetCapsClaimsToRunnableCapacity() {
        assertEquals(0, RelayQueueService.calculateClaimBudget(64, 32, 32));
        assertEquals(7, RelayQueueService.calculateClaimBudget(64, 32, 25));
        assertEquals(32, RelayQueueService.calculateClaimBudget(250, 32, 0));
    }

    @Test
    void aDeliveryEndsWhenItsClaimStopsBeingExtended() {
        var item = QueueItem.ready(new RelaySession(new com.mimecast.robin.smtp.session.Session()));
        RelayQueueService.limitDelivery(item, 1000);
        assertEquals((1000 + RelayQueueService.getMaxDeliverySeconds()) * 1000,
                item.getPayload().getSession().getDeadlineEpochMillis());
    }

    @Test
    void calculateClaimBudgetNeverReturnsNegativeValues() {
        assertEquals(0, RelayQueueService.calculateClaimBudget(64, 8, 20));
    }

    @Test
    void housekeepingReportsTheQueueEveryFewMinutes() {
        // Later than any housekeeping run by other tests.
        long now = Instant.now().getEpochSecond() + 1_000_000;
        long interval = RelayQueueService.QUEUE_REPORT_INTERVAL_SECONDS;
        assertTrue(RelayQueueService.queueReportDue(now));
        assertFalse(RelayQueueService.queueReportDue(now + interval - 1),
                "Counting the rows of a table every node shares is not repeated each housekeeping run");
        assertTrue(RelayQueueService.queueReportDue(now + interval));
    }

    @Test
    void dispatcherErrorsInARowAreWaitedOutLongerAndTracedOnce() {
        RelayQueueService.DispatchErrors errors = new RelayQueueService.DispatchErrors();
        RuntimeException down = new IllegalStateException("queue database down");
        List<Long> waits = new ArrayList<>();
        List<LogEvent> logged = eventsLogged(Level.ERROR, () -> {
            for (int error = 0; error < 7; error++) {
                waits.add(errors.failed(down));
            }
        });
        long first = RelayQueueService.getDispatchIdleMaxMillis();
        assertEquals(List.of(first, first * 2, first * 4, first * 8, first * 16,
                        Math.min(first * 32, RelayQueueService.DISPATCH_ERROR_MAX_MILLIS),
                        RelayQueueService.DISPATCH_ERROR_MAX_MILLIS), waits,
                "A queue failing at once is not tried hundreds of times a second");
        assertEquals(7, logged.size());
        assertEquals(1, logged.stream().filter(event -> event.getThrown() != null).count(),
                "The stack trace is logged once while the errors go on");

        errors.succeeded();
        assertEquals(first, errors.failed(down), "A dispatch without error ends the errors in a row");
    }

    @Test
    void aMissingNodeIdIsWarnedOnceWhenOtherNodesComeToOwnRows() {
        AtomicReference<Boolean> owned = new AtomicReference<>(false);
        PersistentQueue<RelaySession> queue = new PersistentQueue<>(sqlQueue(null, owned));

        List<String> warnings = warningsLogged(() -> {
            RelayQueueService.checkNodeId(queue);
            owned.set(true);
            RelayQueueService.checkNodeId(queue);
            RelayQueueService.checkNodeId(queue);
        });
        assertEquals(1, warnings.size(), "Warned once, when other nodes first own rows: " + warnings);
        assertTrue(warnings.getFirst().startsWith("Neither ROBIN_NODE_ID nor queue.nodeId is set, but other nodes own rows"));

        assertEquals(1, warningsLogged(() -> {
            owned.set(false);
            RelayQueueService.checkNodeId(queue);
            owned.set(true);
            RelayQueueService.checkNodeId(queue);
        }).size(), "Warned again once it applies again");
    }

    @Test
    void aQueueThatDoesNotAnswerKeepsTheLastNodeIdWarning() {
        AtomicReference<Boolean> owned = new AtomicReference<>(false);
        PersistentQueue<RelaySession> queue = new PersistentQueue<>(sqlQueue(null, owned));

        List<String> warnings = warningsLogged(() -> {
            RelayQueueService.checkNodeId(queue);
            owned.set(true);
            RelayQueueService.checkNodeId(queue);
            owned.set(null);
            RelayQueueService.checkNodeId(queue);
            owned.set(true);
            RelayQueueService.checkNodeId(queue);
        });
        assertEquals(1, warnings.size(), "An outage neither warns nor forgets the warning: " + warnings);
    }

    @Test
    void aNodeWithANodeIdIsNotWarned() {
        PersistentQueue<RelaySession> queue = new PersistentQueue<>(sqlQueue("node-a", new AtomicReference<>(true)));

        assertTrue(warningsLogged(() -> RelayQueueService.checkNodeId(queue)).isEmpty());
    }

    @Test
    void rowsNoNodeClaimsAreWarnedOfOncePerSetOfNodes() {
        AtomicReference<Map<String, Long>> waiting = new AtomicReference<>(Map.of());
        List<Long> dueBefore = new ArrayList<>();
        PersistentQueue<RelaySession> queue = new PersistentQueue<>(new SQLQueueDatabase<>(new SQLQueueDatabase.DBConfig(
                "jdbc:postgresql://localhost:5432/robin", "robin", "", "queue", 1, "node-b")) {
            @Override
            protected String getDatabaseType() {
                return "PostgreSQL";
            }

            @Override
            protected String getCreateTableSQL() {
                return "SELECT 1";
            }

            @Override
            public Map<String, Long> waitingRowsOfIdleOwners(long nowEpochSeconds, long dueBeforeEpochSeconds) {
                dueBefore.add(nowEpochSeconds - dueBeforeEpochSeconds);
                if (waiting.get() == null) {
                    throw new IllegalStateException("queue database down");
                }
                return waiting.get();
            }
        });

        List<String> warnings = warningsLogged(() -> {
            RelayQueueService.checkIdleOwners(queue, 10_000);
            waiting.set(Map.of("node-a", 12L));
            RelayQueueService.checkIdleOwners(queue, 10_000);
            waiting.set(Map.of("node-a", 13L));
            RelayQueueService.checkIdleOwners(queue, 10_000);
            waiting.set(null);
            RelayQueueService.checkIdleOwners(queue, 10_000);
            waiting.set(Map.of("node-a", 13L));
            RelayQueueService.checkIdleOwners(queue, 10_000);
        });
        assertEquals(List.of("Queue rows of nodes node-a (12 rows) have waited over 15 minutes with no live claim by"
                + " their node. If a node's ID changed or it was retired, its rows wait for that ID: hand them to the"
                + " node holding their message files with POST /client/queue/adopt and \"fromNode\""), warnings,
                "Warned once while the same nodes leave rows waiting, an outage included");
        assertEquals(RelayQueueService.IDLE_OWNER_SECONDS, dueBefore.getFirst());

        assertEquals(1, warningsLogged(() -> {
            waiting.set(Map.of("node-a", 13L, "node-c", 1L));
            RelayQueueService.checkIdleOwners(queue, 10_000);
            waiting.set(Map.of());
            RelayQueueService.checkIdleOwners(queue, 10_000);
        }).size(), "Warned again once another node leaves rows waiting");
    }

    /**
     * A SQL queue whose rows other nodes own while {@code owned} is true, and that does not answer
     * while it is null.
     */
    private static SQLQueueDatabase<RelaySession> sqlQueue(String nodeId, AtomicReference<Boolean> owned) {
        return new SQLQueueDatabase<>(new SQLQueueDatabase.DBConfig("jdbc:postgresql://localhost:5432/robin", "robin", "",
                "queue", 1, nodeId)) {
            @Override
            protected String getDatabaseType() {
                return "PostgreSQL";
            }

            @Override
            protected String getCreateTableSQL() {
                return "SELECT 1";
            }

            @Override
            public boolean hasNodeOwnedRows() {
                Boolean value = owned.get();
                if (value == null) {
                    throw new IllegalStateException("queue database down");
                }
                return value;
            }
        };
    }

    private static List<String> warningsLogged(Runnable action) {
        return eventsLogged(Level.WARN, action).stream().map(event -> event.getMessage().getFormattedMessage()).toList();
    }

    private static List<LogEvent> eventsLogged(Level level, Runnable action) {
        Logger logger = (Logger) LogManager.getLogger(RelayQueueService.class);
        List<LogEvent> events = new ArrayList<>();
        AbstractAppender appender = new AbstractAppender("relay-queue-service-test", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                if (event.getLevel().isMoreSpecificThan(level)) {
                    events.add(event.toImmutable());
                }
            }
        };
        Level previousLevel = logger.getLevel();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(level);
        try {
            action.run();
        } finally {
            logger.removeAppender(appender);
            logger.setLevel(previousLevel);
            appender.stop();
        }
        return events;
    }
}
