package com.mimecast.robin.queue;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
    void calculateClaimBudgetNeverReturnsNegativeValues() {
        assertEquals(0, RelayQueueService.calculateClaimBudget(64, 8, 20));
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
        assertTrue(warnings.getFirst().startsWith("queue.nodeId is not set, but other nodes own rows"));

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
        Logger logger = (Logger) LogManager.getLogger(RelayQueueService.class);
        List<String> warnings = new ArrayList<>();
        AbstractAppender appender = new AbstractAppender("relay-queue-service-test", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                if (event.getLevel().isMoreSpecificThan(Level.WARN)) {
                    warnings.add(event.getMessage().getFormattedMessage());
                }
            }
        };
        Level previousLevel = logger.getLevel();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.WARN);
        try {
            action.run();
        } finally {
            logger.removeAppender(appender);
            logger.setLevel(previousLevel);
            appender.stop();
        }
        return warnings;
    }
}
