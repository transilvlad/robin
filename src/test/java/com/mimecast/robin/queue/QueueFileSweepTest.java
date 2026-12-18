package com.mimecast.robin.queue;

import com.mimecast.robin.config.BasicConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The queue file sweep removes only old files of the queue folder that no queue item refers to.
 */
class QueueFileSweepTest {

    // Linux records when a file was created or linked and Java cannot set that, so files count as old
    // by sweeping two days from now.
    private static final Instant LATER = Instant.now().plus(Duration.ofDays(2));

    @TempDir
    Path queueDir;

    @Test
    void removesOldFilesNoQueueItemRefersTo() throws Exception {
        String queued = UUID.randomUUID().toString();
        String unqueued = UUID.randomUUID().toString();
        Path queuedFile = file("qeml-" + queued + "-0.eml");
        Path unqueuedFirst = file("qeml-" + unqueued + "-0.eml");
        Path unqueuedSecond = file("qeml-" + unqueued + "-1.eml");
        Path unqueuedRenamed = file("qeml-" + unqueued + "-0." + UUID.randomUUID() + ".0-1.eml");
        Path signing = file(".dkim-5839201.tmp");
        List<Collection<String>> lookups = new ArrayList<>();

        int removed = QueueFileSweep.sweep(queueDir, existing(lookups, queued), LATER);

        assertEquals(4, removed);
        assertTrue(Files.exists(queuedFile), "Its item is queued");
        assertFalse(Files.exists(unqueuedFirst));
        assertFalse(Files.exists(unqueuedSecond));
        assertFalse(Files.exists(unqueuedRenamed), "Named with a suffix when the name was taken");
        assertFalse(Files.exists(signing), "Left by an interrupted DKIM signing");
        assertEquals(List.of(Set.of(queued, unqueued)), lookups, "One lookup for every item with old files");
    }

    @Test
    void leavesFilesWrittenWithinADay() throws Exception {
        Path unqueued = file("qeml-" + UUID.randomUUID() + "-0.eml");
        Path signing = file(".dkim-5839201.tmp");
        List<Collection<String>> lookups = new ArrayList<>();

        assertEquals(0, QueueFileSweep.sweep(queueDir, existing(lookups), Instant.now()));

        assertTrue(Files.exists(unqueued), "May belong to an item still being added");
        assertTrue(Files.exists(signing), "May be a signing in progress");
        assertTrue(lookups.isEmpty(), "Nothing old enough to look up");
    }

    @Test
    void leavesFilesNotNamedForAQueueItem() throws Exception {
        List<Path> others = List.of(
                file("notes.txt"),
                file("qeml-not-a-queue-uid-0.eml"),
                file("qeml-" + UUID.randomUUID() + "-0.eml.part"),
                file(UUID.randomUUID() + ".eml"));
        Files.createDirectory(queueDir.resolve("qeml-" + UUID.randomUUID() + "-0.eml"));

        assertEquals(0, QueueFileSweep.sweep(queueDir, existing(new ArrayList<>()), LATER));

        others.forEach(other -> assertTrue(Files.exists(other), other.toString()));
    }

    @Test
    void removesNothingWhileTheQueueCannotSayWhichItemsExist() throws Exception {
        Path unqueued = file("qeml-" + UUID.randomUUID() + "-0.eml");
        Path signing = file(".dkim-5839201.tmp");

        int removed = QueueFileSweep.sweep(queueDir, uids -> {
            throw new IllegalStateException("Failed to look up queue items");
        }, LATER);

        assertEquals(0, removed);
        assertTrue(Files.exists(unqueued));
        assertTrue(Files.exists(signing));
    }

    @Test
    void aMessageLinkedIntoTheQueueTodayIsNotOldWhateverItsModificationTime(@TempDir Path store) throws Exception {
        Path received = Files.writeString(store.resolve("received.eml"), "Subject: Received\r\n\r\nBody.\r\n");
        Files.setLastModifiedTime(received, FileTime.from(Instant.now().minus(Duration.ofDays(3))));
        Path linked = queueDir.resolve("qeml-" + UUID.randomUUID() + "-0.eml");
        try {
            Files.createLink(linked, received);
        } catch (UnsupportedOperationException e) {
            assumeTrue(false, "Hard links are not supported here");
        }
        assumeTrue(supportsChangeTime(linked), "The file system records no change time");

        assertEquals(0, QueueFileSweep.sweep(queueDir, existing(new ArrayList<>()), Instant.now()));

        assertTrue(Files.exists(linked), "Linked just now, for an item that may still be being added");
    }

    @Test
    void aMissingQueueFolderIsNotSwept() {
        assertEquals(0, QueueFileSweep.sweep(queueDir.resolve("absent"), existing(new ArrayList<>()), LATER));
    }

    @Test
    void leavesFilesWhileTheQueueHoldsNoItemsWaitingForDelivery() throws Exception {
        // As a new, replaced or wrongly configured queue database would.
        PersistentQueue<String> queue = new PersistentQueue<>(new InMemoryQueueDatabase<>());
        Path unqueued = file("qeml-" + UUID.randomUUID() + "-0.eml");

        assertEquals(0, QueueFileSweep.sweep(queueDir, queue, LATER));
        assertTrue(Files.exists(unqueued));

        Path queuedFile = file("qeml-" + queue.enqueue("queued").getUid() + "-0.eml");
        assertEquals(1, QueueFileSweep.sweep(queueDir, queue, LATER));
        assertFalse(Files.exists(unqueued));
        assertTrue(Files.exists(queuedFile));
    }

    @Test
    void isOffUnlessEnabled() {
        assertFalse(QueueFileSweep.isEnabled(new BasicConfig(Map.of())),
                "Upgrades and backend changes do not remove the files of another queue unasked");
        assertTrue(QueueFileSweep.isEnabled(new BasicConfig(Map.of("fileSweep", true))));
    }

    private Path file(String name) throws Exception {
        return Files.writeString(queueDir.resolve(name), "Subject: Queued\r\n\r\nBody.\r\n");
    }

    private static Function<Collection<String>, Set<String>> existing(List<Collection<String>> lookups, String... uids) {
        return asked -> {
            lookups.add(Set.copyOf(asked));
            return Set.of(uids);
        };
    }

    private static boolean supportsChangeTime(Path file) {
        try {
            Files.getAttribute(file, "unix:ctime");
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
