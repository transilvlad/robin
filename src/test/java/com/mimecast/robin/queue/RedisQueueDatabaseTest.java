package com.mimecast.robin.queue;

import com.mimecast.robin.smtp.session.Session;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.exceptions.JedisConnectionException;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for RedisQueueDatabase.
 * <p>These tests require a Redis instance running on localhost:6379.
 * <p>Tests are only run if REDIS_TEST_ENABLED environment variable is set.
 * <p>Every test uses the same queue keys, so they run one at a time.
 */
@EnabledIfEnvironmentVariable(named = "REDIS_TEST_ENABLED", matches = "true")
@Execution(ExecutionMode.SAME_THREAD)
class RedisQueueDatabaseTest {

    private RedisQueueDatabase<RelaySession> database;

    @BeforeEach
    void setUp() {
        database = new RedisQueueDatabase<>();
        try {
            database.initialize();
            database.clear();
        } catch (Exception e) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "Redis not available: " + e.getMessage());
        }
    }

    @AfterEach
    void tearDown() {
        if (database != null) {
            try {
                database.clear();
                database.close();
            } catch (Exception ignored) {
            }
        }
    }

    @Test
    void enqueueWithoutAConnectionReportsTheQueueUnavailable() {
        database.close();

        assertThrows(QueueUnavailableException.class, () -> database.enqueue(QueueItem.ready(relaySession("session-1"))));
    }

    @Test
    void connectsAsAnAclUserAndRefusesAWrongPassword() {
        String user = "robin-queue-test";
        try (Jedis admin = new Jedis("localhost", 6379)) {
            admin.aclSetUser(user, "reset", "on", ">queue-secret", "~*", "+@all");
            try {
                RedisQueueDatabase<RelaySession> asUser = new RedisQueueDatabase<>(Map.of(
                        "user", user, "password", "queue-secret", "queueKey", "robin:queue:acl-test"));
                asUser.initialize();
                try {
                    asUser.enqueue(QueueItem.ready(relaySession("session-acl")));
                    assertEquals(1, asUser.size());
                    asUser.clear();
                } finally {
                    asUser.close();
                }

                RedisQueueDatabase<RelaySession> wrong = new RedisQueueDatabase<>(Map.of(
                        "user", user, "password", "wrong", "queueKey", "robin:queue:acl-test"));
                RuntimeException e = assertThrows(RuntimeException.class, wrong::initialize);
                Throwable cause = e;
                while (cause.getCause() != null) {
                    cause = cause.getCause();
                }
                assertTrue(cause.getMessage().contains("WRONGPASS"), cause.getMessage());
                wrong.close();
            } finally {
                admin.aclDelUser(user);
            }
        }
    }

    @Test
    void testEnqueueClaimAndAcknowledge() {
        RelaySession session1 = relaySession("session-1");
        RelaySession session2 = relaySession("session-2");

        database.enqueue(QueueItem.ready(session1));
        database.enqueue(QueueItem.ready(session2));
        assertEquals(2, database.size());

        long now = Instant.now().getEpochSecond();
        List<QueueItem<RelaySession>> claimed = database.claimReady(10, now, "redis-test", now + 60);

        assertEquals(2, claimed.size());
        assertEquals(2, database.stats().claimedCount());
        for (QueueItem<RelaySession> item : claimed) {
            assertEquals(QueueItemState.CLAIMED, item.getState());
            assertTrue(database.acknowledge(item.getUid()));
        }

        assertEquals(0, database.size());
        assertEquals(0, database.stats().claimedCount());
    }

    @Test
    void testListReturnsActiveItems() {
        database.enqueue(QueueItem.ready(relaySession("session-1")));
        database.enqueue(QueueItem.ready(relaySession("session-2")));
        database.enqueue(QueueItem.ready(relaySession("session-3")));

        QueuePage<RelaySession> page = database.list(0, 10, QueueListFilter.activeOnly());

        assertEquals(3, page.total());
        assertEquals(3, page.items().size());
        assertEquals(Set.of("session-1", "session-2", "session-3"), page.items().stream()
                .map(item -> item.getPayload().getSession().getUID())
                .collect(Collectors.toSet()));
    }

    @Test
    void aListingReadsOnlyThePagesPayloads() {
        RedisQueueDatabase<QueueListWindowTest.Counted> counted = new RedisQueueDatabase<>();
        counted.initialize();
        try {
            counted.clear();
            QueueListWindowTest.assertReadsOnlyThePage(counted);
        } finally {
            counted.clear();
            counted.close();
        }
    }

    @Test
    void anItemWhosePayloadCannotBeReadIsListedAndDeleted() {
        QueueItem<RelaySession> corrupt = database.enqueue(QueueItem.ready(relaySession("session-corrupt")));
        database.enqueue(QueueItem.ready(relaySession("session-readable")));
        try (var admin = new redis.clients.jedis.Jedis("localhost", 6379)) {
            admin.set(("robin:queue:" + corrupt.getUid() + ":payload").getBytes(), new byte[]{9});
        }

        assertThrows(QueuePayloadException.class, () -> database.getByUID(corrupt.getUid()));
        List<QueueItem<RelaySession>> listed = database.list(0, 10, QueueListFilter.activeOnly()).items();
        assertEquals(2, listed.size(), "One unreadable item does not fail the listing");
        QueueItem<RelaySession> unreadable = listed.stream().filter(QueueItem::isUnreadable).findFirst().orElseThrow();
        assertEquals(corrupt.getUid(), unreadable.getUid());
        assertNull(unreadable.getPayload());
        assertEquals(QueueItemState.READY, unreadable.getState());

        assertTrue(database.deleteByUID(corrupt.getUid()));
        assertEquals(1, database.size());
    }

    @Test
    void anItemWhosePayloadIsGoneIsCountedAndListed() {
        QueueItem<RelaySession> orphan = database.enqueue(QueueItem.ready(relaySession("session-orphan")));
        database.enqueue(QueueItem.ready(relaySession("session-readable")));
        try (var admin = new redis.clients.jedis.Jedis("localhost", 6379)) {
            admin.del("robin:queue:" + orphan.getUid() + ":payload");
        }

        QueuePage<RelaySession> page = database.list(0, 10, QueueListFilter.activeOnly());
        assertEquals(page.total(), page.items().size(), "The total counts the items listed");
        assertEquals(orphan.getUid(), page.items().stream().filter(QueueItem::isUnreadable).findFirst().orElseThrow().getUid());
        assertTrue(database.deleteByUID(orphan.getUid()));
    }

    @Test
    void anItemWhoseQueueFieldsCannotBeReadIsListedWithThoseThatCan() {
        QueueItem<RelaySession> corrupt = database.enqueue(QueueItem.ready(relaySession("session-corrupt")));
        database.enqueue(QueueItem.ready(relaySession("session-readable")));
        try (var admin = new redis.clients.jedis.Jedis("localhost", 6379)) {
            admin.hset("robin:queue:" + corrupt.getUid() + ":meta",
                    Map.of("retryCount", "many", "updatedAt", "soon", "lastError", "edited by hand"));
        }

        assertThrows(QueuePayloadException.class, () -> database.getByUID(corrupt.getUid()));
        List<QueueItem<RelaySession>> listed = database.list(0, 10, QueueListFilter.activeOnly()).items();
        assertEquals(2, listed.size(), "One unreadable item does not fail the listing");
        QueueItem<RelaySession> unreadable = listed.stream().filter(QueueItem::isUnreadable).findFirst().orElseThrow();
        assertEquals(corrupt.getUid(), unreadable.getUid());
        assertNull(unreadable.getPayload());
        assertEquals(0, unreadable.getRetryCount(), "A field that does not parse is left unset");
        assertEquals(0, unreadable.getUpdatedAtEpochSeconds());
        assertEquals(QueueItemState.READY, unreadable.getState());
        assertEquals(corrupt.getCreatedAtEpochSeconds(), unreadable.getCreatedAtEpochSeconds());
        assertEquals(corrupt.getNextAttemptAtEpochSeconds(), unreadable.getNextAttemptAtEpochSeconds());
        assertEquals("session-corrupt", unreadable.getSessionUid());
        assertEquals("edited by hand", unreadable.getLastError());

        assertTrue(database.deleteByUID(corrupt.getUid()));
        assertEquals(1, database.size());
    }

    @Test
    void anItemThatCannotBeReadStillExists() {
        QueueItem<RelaySession> corrupt = database.enqueue(QueueItem.ready(relaySession("session-corrupt")));
        QueueItem<RelaySession> readable = database.enqueue(QueueItem.ready(relaySession("session-readable")));
        try (var admin = new redis.clients.jedis.Jedis("localhost", 6379)) {
            admin.set(("robin:queue:" + corrupt.getUid() + ":payload").getBytes(), new byte[]{9});
        }

        assertEquals(Set.of(corrupt.getUid(), readable.getUid()),
                database.existingUIDs(List.of(corrupt.getUid(), readable.getUid(), "absent", readable.getUid())),
                "Its files are kept, and the check does not fail on it");
    }

    @Test
    void aClaimSetsAsideAnItemWhosePayloadCannotBeRead() {
        QueueItem<RelaySession> corrupt = database.enqueue(QueueItem.ready(relaySession("session-corrupt")));
        QueueItem<RelaySession> readable = database.enqueue(QueueItem.ready(relaySession("session-readable")));
        try (var admin = new redis.clients.jedis.Jedis("localhost", 6379)) {
            admin.set(("robin:queue:" + corrupt.getUid() + ":payload").getBytes(), new byte[]{9});
        }
        long now = Instant.now().getEpochSecond();

        List<QueueItem<RelaySession>> claimed = database.claimReady(10, now, "redis-test", now + 60);

        assertEquals(List.of(readable.getUid()), claimed.stream().map(QueueItem::getUid).toList(),
                "The items due with it are still claimed");
        QueueItem<RelaySession> setAside = database.list(0, 10, QueueListFilter.activeOnly()).items().stream()
                .filter(QueueItem::isUnreadable).findFirst().orElseThrow();
        assertEquals(QueueItemState.READY, setAside.getState(), "Its claim is handed back");
        assertEquals(now + QueueDatabase.UNREADABLE_RETRY_SECONDS, setAside.getNextAttemptAtEpochSeconds(),
                "Set aside, so it is not claimed again at once");
        assertTrue(setAside.getLastError().contains("cannot be read"), setAside.getLastError());
        assertEquals(List.of(), database.claimReady(10, now, "redis-test", now + 60));
    }

    @Test
    void aClaimSetsAsideAnItemWhoseQueueFieldsCannotBeRead() {
        QueueItem<RelaySession> corrupt = database.enqueue(QueueItem.ready(relaySession("session-corrupt")));
        QueueItem<RelaySession> readable = database.enqueue(QueueItem.ready(relaySession("session-readable")));
        String metaKey = "robin:queue:" + corrupt.getUid() + ":meta";
        try (var admin = new redis.clients.jedis.Jedis("localhost", 6379)) {
            admin.hset(metaKey, "retryCount", "many");
        }
        long now = Instant.now().getEpochSecond();

        List<QueueItem<RelaySession>> claimed = database.claimReady(10, now, "redis-test", now + 60);

        assertEquals(List.of(readable.getUid()), claimed.stream().map(QueueItem::getUid).toList(),
                "The items due with it are still claimed");
        try (var admin = new redis.clients.jedis.Jedis("localhost", 6379)) {
            Map<String, String> meta = admin.hgetAll(metaKey);
            assertEquals(QueueItemState.READY.name(), meta.get("state"), "Its claim is handed back");
            assertEquals("", meta.get("claimOwner"));
            assertEquals(String.valueOf(now + QueueDatabase.UNREADABLE_RETRY_SECONDS), meta.get("nextAttemptAt"),
                    "Set aside, so it is not claimed again at once");
            assertTrue(meta.get("lastError").contains("cannot be read"), meta.get("lastError"));
        }
        assertEquals(List.of(), database.claimReady(10, now, "redis-test", now + 60));
    }

    @Test
    void aClaimByUidLeavesAnItemThatCannotBeReadUnclaimed() {
        QueueItem<RelaySession> corrupt = database.enqueue(QueueItem.ready(relaySession("session-corrupt")));
        try (var admin = new redis.clients.jedis.Jedis("localhost", 6379)) {
            admin.set(("robin:queue:" + corrupt.getUid() + ":payload").getBytes(), new byte[]{9});
        }
        long now = Instant.now().getEpochSecond();

        assertThrows(QueuePayloadException.class, () -> database.claimByUID(corrupt.getUid(), "redis-test", now + 300));

        assertTrue(database.deleteUnlessClaimed(corrupt.getUid(), now), "No claim keeps it from being deleted");
    }

    @Test
    void aPurgeThatFailsPartWayReturnsTheItemsItRemoved() {
        AtomicInteger read = new AtomicInteger();
        RedisQueueDatabase<RelaySession> failing = new RedisQueueDatabase<>() {
            @Override
            QueueItem<RelaySession> getListed(String uid, Map<String, String> meta, byte[] payload) {
                if (read.incrementAndGet() == 2) {
                    throw new JedisConnectionException("Connection reset");
                }
                return super.getListed(uid, meta, payload);
            }
        };
        failing.initialize();
        try {
            List<QueueItem<RelaySession>> dead = List.of(
                    failing.enqueue(QueueItem.ready(relaySession("session-dead-1"))),
                    failing.enqueue(QueueItem.ready(relaySession("session-dead-2"))));
            failing.applyMutations(new QueueMutationBatch<>(
                    dead.stream().map(item -> QueueMutation.dead(item, "550 No such user")).toList(), List.of()));

            List<QueueItem<RelaySession>> purged = failing.purgeDead(Instant.now().getEpochSecond() + 60, 10);

            assertEquals(1, purged.size(), "Their files are only known from here, so they are still returned");
            assertFalse(failing.existingUIDs(List.of(purged.getFirst().getUid())).contains(purged.getFirst().getUid()));
        } finally {
            failing.close();
        }
    }

    @Test
    void testRescheduleMakesClaimedItemReadyAgain() {
        RelaySession relaySession = relaySession("retry");
        QueueItem<RelaySession> item = database.enqueue(QueueItem.ready(relaySession));
        long now = Instant.now().getEpochSecond();
        QueueItem<RelaySession> claimed = database.claimReady(1, now, "redis-test", now + 60).getFirst();

        relaySession.bumpRetryCount();
        claimed.setPayload(relaySession).setRetryCount(relaySession.getRetryCount());
        long nextAttempt = now + 120;

        assertTrue(database.reschedule(claimed, nextAttempt, "temporary failure"));

        QueueItem<RelaySession> updated = database.getByUID(item.getUid());
        assertNotNull(updated);
        assertEquals(QueueItemState.READY, updated.getState());
        assertEquals(1, updated.getRetryCount());
        assertEquals(nextAttempt, updated.getNextAttemptAtEpochSeconds());
        assertEquals("temporary failure", updated.getLastError());
    }

    @Test
    void testReleaseExpiredClaims() {
        QueueItem<RelaySession> item = database.enqueue(QueueItem.ready(relaySession("expired")));
        long now = Instant.now().getEpochSecond();
        database.claimReady(1, now, "redis-test", now - 1);

        int released = database.releaseExpiredClaims(now);

        assertEquals(1, released);
        QueueItem<RelaySession> updated = database.getByUID(item.getUid());
        assertNotNull(updated);
        assertEquals(QueueItemState.READY, updated.getState());
        assertEquals(1, database.stats().readyCount());
        assertEquals(0, database.stats().claimedCount());
    }

    @Test
    void testDeleteByUID() {
        QueueItem<RelaySession> first = database.enqueue(QueueItem.ready(relaySession("session-1")));
        QueueItem<RelaySession> second = database.enqueue(QueueItem.ready(relaySession("session-2")));
        QueueItem<RelaySession> third = database.enqueue(QueueItem.ready(relaySession("session-3")));

        assertTrue(database.deleteByUID(second.getUid()));
        assertFalse(database.deleteByUID(second.getUid()));
        assertFalse(database.deleteByUID("missing"));
        assertEquals(2, database.size());
        assertEquals(Set.of(first.getUid(), third.getUid()), database.list(0, 10, QueueListFilter.activeOnly()).items().stream()
                .map(QueueItem::getUid)
                .collect(Collectors.toSet()));
    }

    @Test
    void testDeleteByUIDs() {
        QueueItem<RelaySession> first = database.enqueue(QueueItem.ready(relaySession("session-1")));
        QueueItem<RelaySession> second = database.enqueue(QueueItem.ready(relaySession("session-2")));
        QueueItem<RelaySession> third = database.enqueue(QueueItem.ready(relaySession("session-3")));
        QueueItem<RelaySession> fourth = database.enqueue(QueueItem.ready(relaySession("session-4")));

        int removed = database.deleteByUIDs(List.of(first.getUid(), third.getUid(), "missing"));

        assertEquals(2, removed);
        assertEquals(2, database.size());
        assertEquals(Set.of(second.getUid(), fourth.getUid()), database.list(0, 10, QueueListFilter.activeOnly()).items().stream()
                .map(QueueItem::getUid)
                .collect(Collectors.toSet()));
    }

    @Test
    void testMarkDeadMovesItemOutOfActiveQueue() {
        QueueItem<RelaySession> item = database.enqueue(QueueItem.ready(relaySession("dead")));

        assertTrue(database.markDead(item.getUid(), "permanent failure"));

        QueueItem<RelaySession> updated = database.getByUID(item.getUid());
        assertNotNull(updated);
        assertEquals(0, database.size());
        assertEquals(QueueItemState.DEAD, updated.getState());
        assertEquals(1, database.stats().deadCount());
        assertEquals(0, database.stats().readyCount());
    }

    @Test
    void testClear() {
        database.enqueue(QueueItem.ready(relaySession("session-1")));
        database.enqueue(QueueItem.ready(relaySession("session-2")));
        database.enqueue(QueueItem.ready(relaySession("session-3")));

        database.clear();

        assertEquals(0, database.size());
        assertEquals(0, database.stats().readyCount());
        assertTrue(database.list(0, 10, QueueListFilter.activeOnly()).items().isEmpty());
        assertNull(database.getByUID("missing"));
    }

    @Test
    void testLargeQueue() {
        int itemCount = 100;
        for (int i = 0; i < itemCount; i++) {
            database.enqueue(QueueItem.ready(relaySession("session-" + i)));
        }

        QueuePage<RelaySession> page = database.list(0, itemCount, QueueListFilter.activeOnly());

        assertEquals(itemCount, database.size());
        assertEquals(itemCount, page.total());
        assertEquals(itemCount, page.items().size());
    }

    @Test
    void claimByUidTakesOnlyReadyItems() {
        long now = Instant.now().getEpochSecond();
        QueueItem<RelaySession> busy = database.enqueue(QueueItem.ready(relaySession("busy")));
        assertEquals(1, database.claimReady(1, now, "worker", now + 60).size());
        QueueItem<RelaySession> future = database.enqueue(QueueItem.ready(relaySession("future")).readyAt(now + 3600));
        QueueItem<RelaySession> dead = database.enqueue(QueueItem.ready(relaySession("dead")));
        database.markDead(dead.getUid(), "permanent failure");

        assertNull(database.claimByUID(busy.getUid(), "admin", now + 300));
        assertEquals("worker", database.getByUID(busy.getUid()).getClaimOwner());
        assertNull(database.claimByUID(dead.getUid(), "admin", now + 300));
        assertNull(database.claimByUID("missing", "admin", now + 300));

        QueueItem<RelaySession> claimed = database.claimByUID(future.getUid(), "admin", now + 300);
        assertNotNull(claimed);
        assertEquals(QueueItemState.CLAIMED, claimed.getState());
        assertEquals("admin", claimed.getClaimOwner());
        assertNull(database.claimByUID(future.getUid(), "admin", now + 300));
        assertTrue(database.claimReady(10, now + 7200, "worker", now + 7300).isEmpty());
    }

    @Test
    void discardsOutcomesOfExpiredClaims() {
        RedisQueueDatabase<String> strings = new RedisQueueDatabase<>();
        strings.initialize();
        try {
            QueueClaimFencingTest.assertDiscardsOutcomesOfExpiredClaims(strings);
            QueueClaimFencingTest.assertExtendsHeldClaims(strings);
            QueueClaimFencingTest.assertPostponesWithoutThePayload(strings);
            strings.clear();
            QueueDeadRetentionTest.assertPurgesOnlyLongDeadItems(strings);
        } finally {
            strings.clear();
            strings.close();
        }
    }

    @Test
    void anOutcomeWhoseClaimIsTakenWhileItIsWrittenIsCheckedAgain() {
        TakenOver strings = new TakenOver(1);
        strings.initialize();
        try {
            long now = Instant.now().getEpochSecond();
            strings.clear();
            strings.enqueue(QueueItem.ready("payload"));
            QueueItem<String> worker = strings.claimReady(1, now + 1, "worker", now + 60).getFirst();

            Set<String> unapplied = strings.applyMutations(new QueueMutationBatch<>(List.of(
                    QueueMutation.reschedule(worker, now + 300, "later").withDerivedItems(List.of("notification"))),
                    List.of()));

            assertEquals(Set.of(worker.getUid()), unapplied, "The write is aborted and the claim checked again");
            assertEquals("other", strings.getByUID(worker.getUid()).getClaimOwner());
            assertEquals(1, strings.size(), "The derived item is not queued");
        } finally {
            strings.clear();
            strings.close();
        }
    }

    @Test
    void outcomesWhoseClaimsKeepChangingAreNotApplied() {
        TakenOver strings = new TakenOver(Integer.MAX_VALUE);
        strings.initialize();
        try {
            long now = Instant.now().getEpochSecond();
            strings.clear();
            strings.enqueue(QueueItem.ready("payload"));
            QueueItem<String> worker = strings.claimReady(1, now + 1, "worker", now + 60).getFirst();

            assertThrows(RuntimeException.class, () -> strings.applyMutations(new QueueMutationBatch<>(List.of(
                    QueueMutation.reschedule(worker, now + 300, "later").withDerivedItems(List.of("notification"))),
                    List.of())));

            assertEquals(QueueItemState.CLAIMED, strings.getByUID(worker.getUid()).getState());
            assertEquals(1, strings.size(), "Nothing of the batch is written");
        } finally {
            strings.clear();
            strings.close();
        }
    }

    @Test
    void anItemBeingDeliveredIsNotDeleted() {
        long now = Instant.now().getEpochSecond();
        database.enqueue(QueueItem.ready(relaySession("delivering")).readyAt(now));
        String delivering = database.claimReady(1, now, "redis-test", now + 60).getFirst().getUid();
        database.enqueue(QueueItem.ready(relaySession("expired")).readyAt(now));
        String expired = database.claimReady(1, now, "redis-test", now - 1).getFirst().getUid();
        QueueItem<RelaySession> ready = database.enqueue(QueueItem.ready(relaySession("ready")).readyAt(now));

        assertFalse(database.deleteUnlessClaimed(delivering, now));
        assertNotNull(database.getByUID(delivering));
        assertTrue(database.deleteUnlessClaimed(expired, now), "Its claim expired");
        assertTrue(database.deleteUnlessClaimed(ready.getUid(), now));
        assertFalse(database.deleteUnlessClaimed("missing", now));
        assertEquals(List.of(delivering), database.list(0, 10, QueueListFilter.activeOnly()).items().stream()
                .map(QueueItem::getUid).toList());
        assertEquals(1, database.stats().claimedCount());
        assertEquals(0, database.stats().readyCount());
    }

    @Test
    void nodesSharingTheQueueKeyReportOneQueueId() {
        RedisQueueDatabase<RelaySession> other = new RedisQueueDatabase<>();
        other.initialize();
        try (Jedis jedis = new Jedis("localhost", 6379)) {
            jedis.del("robin:queue:id");
            String id = database.getQueueId();

            assertNotNull(id);
            assertEquals(id, other.getQueueId());
            database.clear();
            assertEquals(id, database.getQueueId(), "Clearing the queue keeps its ID");

            jedis.del("robin:queue:id");
            String renewed = other.getQueueId();
            assertNotEquals(id, renewed, "A deleted ID is replaced");
            assertEquals(renewed, database.getQueueId(), "Every node follows the new ID");
        } finally {
            other.close();
        }
    }

    @Test
    void aQueueThatCannotBeReachedReportsNoQueueId() {
        database.close();

        assertNull(database.getQueueId());
    }

    private RelaySession relaySession(String sessionUid) {
        return new RelaySession(new Session().setUID(sessionUid));
    }

    /**
     * Another worker takes the item over under a new claim each time its claim is checked, which
     * aborts the write that follows the check.
     */
    private static class TakenOver extends RedisQueueDatabase<String> {
        private int takeovers;
        private long claimUntil = Instant.now().getEpochSecond() + 1_000;

        TakenOver(int takeovers) {
            this.takeovers = takeovers;
        }

        @Override
        QueueItem<String> storedClaim(Map<String, String> meta) {
            if (takeovers > 0) {
                takeovers--;
                releaseExpiredClaims(claimUntil);
                claimReady(1, claimUntil, "other", ++claimUntil);
            }
            return super.storedClaim(meta);
        }
    }
}
