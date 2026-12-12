package com.mimecast.robin.queue;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;

/**
 * Moves a retired node's queue rows, or rows no node owns, to this node.
 *
 * <p>Only the node holding a message's files can deliver it, so a row is taken only when every
 * file it references exists here, for example after the retired node's queue folder was copied
 * to the same path on this node. A row still held under a live claim is left alone, as is a row
 * whose files are missing or whose payload cannot be read, so its files cannot be known.
 */
public final class QueueAdoption {
    private static final Logger log = LogManager.getLogger(QueueAdoption.class);
    private static final int PAGE_SIZE = 500;

    private QueueAdoption() {}

    /**
     * Rows taken, or that a dry run would take, and rows left with the other node.
     *
     * @param adopted      Rows given to this node.
     * @param missingFiles Rows whose files are not on this node.
     * @param notReady     Rows still claimed under a live claim, or changed while adopting.
     * @param unreadable   Rows whose payload cannot be read.
     */
    public record Result(List<String> adopted, List<String> missingFiles, List<String> notReady,
                         List<String> unreadable) {
    }

    /**
     * Gives this node the rows {@code fromNode} owns whose files are here.
     *
     * @param fromNode The node whose rows to take, or null for the rows no node owns.
     * @param dryRun   When true, only reports what would be adopted.
     */
    public static Result adopt(PersistentQueue<RelaySession> queue, String fromNode, boolean dryRun, long now) {
        return adopt(queue, fromNode, dryRun, now, PAGE_SIZE);
    }

    static Result adopt(PersistentQueue<RelaySession> queue, String fromNode, boolean dryRun, long now, int pageSize) {
        QueueListFilter filter = QueueListFilter.activeOnly()
                .setStates(EnumSet.allOf(QueueItemState.class))
                .setOwnerNode(fromNode)
                .setUnowned(fromNode == null);
        List<String> adopted = new ArrayList<>();
        List<String> missingFiles = new ArrayList<>();
        List<String> notReady = new ArrayList<>();
        List<String> unreadable = new ArrayList<>();

        // Each page starts after the last row listed, so rows that leave the listing meanwhile,
        // adopted here or changed by other nodes, move no row past a page.
        while (true) {
            List<QueueItem<RelaySession>> page = queue.list(0, pageSize, filter).items();
            if (page.isEmpty()) {
                break;
            }
            for (QueueItem<RelaySession> item : page) {
                if (item.isUnreadable()) {
                    unreadable.add(item.getUid());
                } else if (item.getState() == QueueItemState.CLAIMED && item.getClaimedUntilEpochSeconds() > now) {
                    notReady.add(item.getUid());
                } else if (!filesPresent(item)) {
                    missingFiles.add(item.getUid());
                } else if (dryRun || queue.adopt(item.getUid(), fromNode, now)) {
                    adopted.add(item.getUid());
                } else {
                    notReady.add(item.getUid());
                }
            }
            filter.setAfter(page.getLast());
        }

        log.info("Queue adoption from {}: dryRun={}, adopted={}, missingFiles={}, notReady={}",
                fromNode == null ? "rows no node owns" : "node " + fromNode, dryRun, adopted.size(),
                missingFiles.size(), notReady.size());
        if (!unreadable.isEmpty()) {
            log.warn("Queue rows left out of adoption, their payload cannot be read: {}", unreadable);
        }
        return new Result(adopted, missingFiles, notReady, unreadable);
    }

    /**
     * Checks that every file the item's envelopes reference exists on this node.
     */
    private static boolean filesPresent(QueueItem<RelaySession> item) {
        RelaySession relay = item.getPayload();
        if (relay == null || relay.getSession() == null) {
            return true;
        }
        return RelayDequeue.collectCleanupPaths(relay.getSession().getEnvelopes()).stream().allMatch(Files::exists);
    }
}
