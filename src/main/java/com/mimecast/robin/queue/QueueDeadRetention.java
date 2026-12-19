package com.mimecast.robin.queue;

import com.mimecast.robin.config.BasicConfig;
import com.mimecast.robin.main.Config;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.time.Duration;
import java.util.List;

/**
 * Removes dead queue items, and their message files, once they have been dead for
 * {@code queue.deadRetentionDays}, so that mail that could not be delivered does not fill the queue
 * database and storage for good. Left unset, or {@code 0}, dead items are kept forever, so an
 * upgrade removes nothing an operator did not ask to remove; the shipped configuration keeps 30 days.
 * <p>Until then a dead item can be listed, retried or deleted by an administrator. A SQL queue
 * shared by nodes has each node remove only the rows it may deliver, whose files are on its disk.
 */
public final class QueueDeadRetention {
    private static final Logger log = LogManager.getLogger(QueueDeadRetention.class);

    /**
     * How often dead items are removed.
     */
    public static final Duration INTERVAL = Duration.ofHours(1);

    /**
     * Most items removed at once, read with their payloads so their files can be removed.
     */
    static final int BATCH = 500;

    /**
     * Most items removed in one run, so a backlog is worked off over several runs.
     */
    static final int MAX_PER_RUN = 50 * BATCH;

    private QueueDeadRetention() {
        throw new IllegalStateException("Static class");
    }

    /**
     * Days a dead item is kept, from {@code queue.deadRetentionDays}, or 0, as when unset, to keep them forever.
     */
    public static long days() {
        return days(Config.getServer().getQueue());
    }

    static long days(BasicConfig queueConfig) {
        return Math.max(0, queueConfig.getLongProperty("deadRetentionDays", 0L));
    }

    /**
     * Removes the items dead for longer than kept, and their files.
     *
     * @param queue           Queue.
     * @param nowEpochSeconds Current time.
     * @param days            Days a dead item is kept, or 0 to keep them forever.
     * @return Number of items removed.
     */
    public static int purge(PersistentQueue<RelaySession> queue, long nowEpochSeconds, long days) {
        if (days <= 0) {
            return 0;
        }
        long deadBefore = nowEpochSeconds - Duration.ofDays(days).toSeconds();
        int purged = 0;
        while (purged < MAX_PER_RUN) {
            List<QueueItem<RelaySession>> items = queue.purgeDead(deadBefore, BATCH);
            for (QueueItem<RelaySession> item : items) {
                if (item.isUnreadable()) {
                    // Its files are not known from its payload, so they are found by its UID.
                    QueueFiles.deleteItemFiles(item.getUid());
                } else {
                    QueueFiles.deletePersistedFiles(item.getPayload());
                }
            }
            purged += items.size();
            if (items.size() < BATCH) {
                break;
            }
        }
        if (purged > 0) {
            log.info("Removed {} queue items dead for over {} days, with their files", purged, days);
        }
        return purged;
    }
}
