package com.mimecast.robin.queue;

import com.mimecast.robin.config.BasicConfig;
import com.mimecast.robin.main.Config;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Removes message files from the queue folder that no queue item refers to.
 * <p>Such files are left when the queue database stopped answering while an item was added and
 * never applied it, when an administrator deleted an item through another node, or when Robin
 * stopped between writing an item's files and queueing it. Only files named for a queue item, and
 * the temporary files of DKIM signing, are considered, once a day has passed since they were
 * written or linked: a younger file may belong to an item still being added. An item in any state,
 * owned by any node, keeps its files, and nothing is removed while the queue cannot say which
 * items exist, nor while it holds no items waiting for delivery: a new, replaced or wrongly
 * configured queue database holds none either, and would have every file removed.
 * <p>The queue must be the only one keeping files in this storage path: the files of another
 * queue, as one sharing the path or the one used before the queue backend was changed, would be
 * removed. So the sweep is off unless {@code queue.fileSweep} is set.
 */
public final class QueueFileSweep {
    private static final Logger log = LogManager.getLogger(QueueFileSweep.class);

    /**
     * How long a file is left alone after it was written or linked.
     */
    static final Duration MIN_AGE = Duration.ofDays(1);

    /**
     * How often the queue folder is swept.
     */
    public static final Duration INTERVAL = Duration.ofHours(1);

    /**
     * A queue item's message file: qeml-&lt;item UID&gt;-&lt;envelope&gt;.eml, with a suffix when that name was taken.
     */
    private static final Pattern ITEM_FILE = Pattern.compile(
            "^qeml-([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})-[0-9]+(\\..+)?\\.eml$");

    /**
     * A temporary file DKIM signing writes before it replaces a queue file.
     */
    private static final Pattern SIGNING_FILE = Pattern.compile("^\\.dkim-.+\\.tmp$");

    private QueueFileSweep() {
        throw new IllegalStateException("Static class");
    }

    /**
     * Whether {@code queue.fileSweep} is set, off by default.
     */
    public static boolean isEnabled() {
        return isEnabled(Config.getServer().getQueue());
    }

    static boolean isEnabled(BasicConfig queueConfig) {
        return queueConfig.getBooleanProperty("fileSweep", false);
    }

    /**
     * Logs whether this node's queue folder is swept, so an administrator learns at startup which
     * folder the sweep removes files from.
     */
    public static void logSetting() {
        if (isEnabled()) {
            log.info("Queue file sweep on: files in {} that no queue item refers to are removed {} hours after "
                    + "they were written; no other queue may keep files there", queueDir(), MIN_AGE.toHours());
        } else {
            log.info("Queue file sweep off: files in {} that no queue item refers to are kept; set fileSweep "
                    + "once this queue is the only one keeping files there", queueDir());
        }
    }

    /**
     * Sweeps this node's queue folder.
     *
     * @param queue Queue whose items keep their files.
     * @param now   Current time.
     * @return Number of files removed.
     */
    public static int sweep(PersistentQueue<?> queue, Instant now) {
        return sweep(queueDir(), queue, now);
    }

    /**
     * This node's queue folder.
     */
    private static Path queueDir() {
        return Paths.get(Config.getServer().getStorage().getStringProperty("path", "/tmp/store"), "queue");
    }

    /**
     * Sweeps a queue folder against the queue's items, unless the queue holds none waiting for delivery.
     *
     * @param queueDir Queue folder.
     * @param queue    Queue whose items keep their files.
     * @param now      Current time.
     * @return Number of files removed.
     */
    static int sweep(Path queueDir, PersistentQueue<?> queue, Instant now) {
        return sweep(queueDir, uids -> {
            if (queue.isEmpty()) {
                throw new IllegalStateException("it holds no items waiting for delivery");
            }
            return queue.existingUIDs(uids);
        }, now);
    }

    /**
     * Removes the files of the folder that are old enough and that no queue item refers to.
     *
     * @param queueDir     Queue folder.
     * @param existingUIDs Returns those of the given item UIDs that name a queue item.
     * @param now          Current time.
     * @return Number of files removed.
     */
    static int sweep(Path queueDir, Function<Collection<String>, Set<String>> existingUIDs, Instant now) {
        if (!Files.isDirectory(queueDir)) {
            return 0;
        }
        Instant cutoff = now.minus(MIN_AGE);
        Map<String, List<Path>> itemFiles = new HashMap<>();
        List<Path> unused = new ArrayList<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(queueDir)) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                Matcher item = ITEM_FILE.matcher(name);
                boolean signing = SIGNING_FILE.matcher(name).matches();
                if ((item.matches() || signing) && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                        && changedBefore(file, cutoff)) {
                    if (signing) {
                        unused.add(file);
                    } else {
                        itemFiles.computeIfAbsent(item.group(1), uid -> new ArrayList<>()).add(file);
                    }
                }
            }
        } catch (IOException e) {
            log.warn("Queue folder not swept, it could not be read: {}", e.getMessage());
            return 0;
        }

        if (!itemFiles.isEmpty()) {
            Set<String> existing;
            try {
                existing = existingUIDs.apply(itemFiles.keySet());
            } catch (RuntimeException e) {
                log.warn("Queue folder not swept, the queue could not say which items exist: {}", e.getMessage());
                return 0;
            }
            itemFiles.forEach((uid, paths) -> {
                if (!existing.contains(uid)) {
                    unused.addAll(paths);
                }
            });
        }

        int removed = 0;
        for (Path file : unused) {
            try {
                if (Files.deleteIfExists(file)) {
                    removed++;
                    log.debug("Removed queue file no queue item refers to: {}", file);
                }
            } catch (IOException e) {
                log.warn("Queue file not removed: {}: {}", file, e.getMessage());
            }
        }
        if (removed > 0) {
            log.info("Removed {} queue files that no queue item refers to, written over {} hours ago",
                    removed, MIN_AGE.toHours());
        }
        return removed;
    }

    /**
     * Whether the file was last written or linked before the cutoff. A hard link keeps its message's
     * modification time, so where the file system records it, the change time says when it was linked.
     * A file whose times cannot be read, such as one removed meanwhile, is left alone.
     */
    private static boolean changedBefore(Path file, Instant cutoff) {
        try {
            Instant changed = Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toInstant();
            try {
                Instant linked = ((FileTime) Files.getAttribute(file, "unix:ctime", LinkOption.NOFOLLOW_LINKS)).toInstant();
                if (linked.isAfter(changed)) {
                    changed = linked;
                }
            } catch (UnsupportedOperationException | IllegalArgumentException e) {
                // No change time on this file system: the modification time is all there is.
            }
            return changed.isBefore(cutoff);
        } catch (IOException e) {
            return false;
        }
    }
}
