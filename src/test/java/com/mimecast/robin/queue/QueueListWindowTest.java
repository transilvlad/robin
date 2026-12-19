package com.mimecast.robin.queue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.Serial;
import java.io.Serializable;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A listing page reads only the payloads of the items on it, so paging through a large queue does
 * not read the whole queue for each page.
 */
class QueueListWindowTest {

    private static final int ITEMS = 400;

    @TempDir
    Path tempDir;

    @Test
    void mapDbReadsOnlyThePage() {
        MapDBQueueDatabase<Counted> database = new MapDBQueueDatabase<>(tempDir.resolve("list.db").toFile(), 1);
        database.initialize();
        try {
            assertReadsOnlyThePage(database);
        } finally {
            database.close();
        }
    }

    @Test
    void redisListsAnItemWhosePayloadIsGoneAsOneThatCannotBeRead() {
        // Counted in a listing's total, so it is listed too, and can be found and deleted.
        QueueItem<Counted> listed = new RedisQueueDatabase<Counted>(Map.of()).getListed("orphan",
                Map.of("uid", "orphan", "state", "READY", "createdAt", "100", "nextAttemptAt", "200"), null);
        assertTrue(listed.isUnreadable());
        assertEquals("orphan", listed.getUid());
        assertEquals(100, listed.getCreatedAtEpochSeconds());
        assertEquals(200, listed.getNextAttemptAtEpochSeconds());
        assertEquals(QueueItemState.READY, listed.getState());
    }

    static void assertReadsOnlyThePage(QueueDatabase<Counted> database) {
        List<Counted> payloads = new ArrayList<>();
        for (int i = 0; i < ITEMS; i++) {
            payloads.add(new Counted("item-" + i));
        }
        database.applyMutations(new QueueMutationBatch<>(List.of(), payloads));
        List<QueueItem<Counted>> all = database.list(0, ITEMS, null).items();
        for (int i = 0; i < 10; i++) {
            database.markDead(all.get(i).getUid(), "550 dead");
        }

        Counted.READS.set(0);
        QueuePage<Counted> page = database.list(10, 5, QueueListFilter.activeOnly());
        assertEquals(ITEMS - 10, page.total());
        assertEquals(5, page.items().size());
        assertEquals(all.subList(20, 25).stream().map(QueueItem::getUid).toList(),
                page.items().stream().map(QueueItem::getUid).toList());
        // MapDB reads a page's neighbours stored beside it too; far fewer than the queue still.
        assertTrue(Counted.READS.get() < ITEMS / 2, "Read " + Counted.READS.get() + " payloads for a page of 5");

        QueuePage<Counted> dead = database.list(0, 100, QueueListFilter.activeOnly().setStates(EnumSet.of(QueueItemState.DEAD)));
        assertEquals(10, dead.total());
        assertEquals(QueueItemState.DEAD, dead.items().getFirst().getState());

        QueuePage<Counted> after = database.list(0, 3, QueueListFilter.activeOnly().setAfter(all.get(ITEMS - 3)));
        assertEquals(2, after.total());

        String searched = all.get(30).getUid();
        QueuePage<Counted> found = database.list(0, 10, QueueListFilter.activeOnly().setSearch(searched));
        assertEquals(1, found.total());
        assertEquals(all.get(30).getPayload().name(), found.items().getFirst().getPayload().name());
    }

    /**
     * A payload that counts how often it is read.
     */
    record Counted(String name) implements Serializable {
        static final AtomicInteger READS = new AtomicInteger();

        @Serial
        private Object readResolve() {
            READS.incrementAndGet();
            return this;
        }
    }
}
