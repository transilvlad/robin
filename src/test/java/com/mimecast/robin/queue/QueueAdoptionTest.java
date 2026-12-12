package com.mimecast.robin.queue;

import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.session.Session;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Adopting a retired node's rows: only rows whose files are on this node and that no live claim
 * holds are taken.
 */
class QueueAdoptionTest {
    private static final long NOW = 1_000;

    @TempDir
    Path directory;

    private NodeOwnedQueueDatabase database;
    private long created = NOW - 100;
    private PersistentQueue<RelaySession> queue;

    @BeforeEach
    void setUp() throws Exception {
        database = new NodeOwnedQueueDatabase("node-b");
        queue = new PersistentQueue<>(database);
        enqueue("present", "node-a", file("present.eml"));
        enqueue("missing", "node-a", directory.resolve("missing.eml"));
        enqueue("claimed", "node-a", file("claimed.eml"));
        enqueue("expired", "node-a", file("expired.eml"));
        enqueue("other", "node-c", file("other.eml"));
        enqueue("legacy", null, file("legacy.eml"));
        database.claimByUID("claimed", "worker-a", NOW + 60);
        database.claimByUID("expired", "worker-a", NOW);
    }

    @Test
    void aDryRunReportsWithoutTakingRows() {
        QueueAdoption.Result result = QueueAdoption.adopt(queue, "node-a", true, NOW, 2);

        assertEquals(List.of("present", "expired"), result.adopted());
        assertEquals(List.of("missing"), result.missingFiles());
        assertEquals(List.of("claimed"), result.notReady());
        assertEquals("node-a", database.getOwner("present"), "A dry run changes nothing");
        assertEquals(QueueItemState.CLAIMED, database.getByUID("expired").getState());
    }

    @Test
    void rowsWhoseFilesAreHereAreTaken() {
        QueueAdoption.Result result = QueueAdoption.adopt(queue, "node-a", false, NOW, 2);

        assertEquals(List.of("present", "expired"), result.adopted());
        assertEquals(List.of("missing"), result.missingFiles());
        assertEquals(List.of("claimed"), result.notReady());
        assertEquals("node-b", database.getOwner("present"));
        assertEquals("node-b", database.getOwner("expired"));
        assertEquals(QueueItemState.READY, database.getByUID("expired").getState(), "Its expired claim is released");
        assertEquals(QueueItemState.CLAIMED, database.getByUID("claimed").getState());
        assertEquals("node-a", database.getOwner("missing"), "The next attempt needs files this node lacks");
        assertEquals("node-a", database.getOwner("claimed"), "A live claim is left to its node");
        assertEquals("node-c", database.getOwner("other"));
    }

    @Test
    void aRowTakenElsewhereMeanwhileDoesNotHideTheNextRow() {
        database.takenFirstBy("present", "node-c");

        QueueAdoption.Result result = QueueAdoption.adopt(queue, "node-a", false, NOW, 2);

        assertEquals(List.of("expired"), result.adopted());
        assertEquals(List.of("missing"), result.missingFiles());
        assertEquals(List.of("present", "claimed"), result.notReady());
    }

    @Test
    void aRowLeavingTheListingMeanwhileHidesNoLaterRow() {
        database.removedAfterListing("present");

        QueueAdoption.Result result = QueueAdoption.adopt(queue, "node-a", true, NOW, 2);

        assertEquals(List.of("present", "expired"), result.adopted());
        assertEquals(List.of("missing"), result.missingFiles());
        assertEquals(List.of("claimed"), result.notReady(), "The row after the first page is still examined");
    }

    @Test
    void aRowWhosePayloadCannotBeReadIsLeftAndReported() {
        database.unreadable("present");

        QueueAdoption.Result result = QueueAdoption.adopt(queue, "node-a", false, NOW, 2);

        assertEquals(List.of("present"), result.unreadable(), "Its files cannot be known");
        assertEquals(List.of("expired"), result.adopted(), "The rows after it are still taken");
        assertEquals("node-a", database.getOwner("present"));
    }

    @Test
    void rowsNoNodeOwnsAreTakenWhenAsked() {
        QueueAdoption.Result result = QueueAdoption.adopt(queue, null, false, NOW, 2);

        assertEquals(List.of("legacy"), result.adopted());
        assertEquals(List.of(), result.missingFiles());
        assertEquals(List.of(), result.notReady());
        assertEquals("node-b", database.getOwner("legacy"));
        assertEquals("node-a", database.getOwner("present"), "Owned rows are left alone");
    }

    private void enqueue(String uid, String owner, Path file) {
        MessageEnvelope envelope = new MessageEnvelope();
        envelope.setMail("author@example.com");
        envelope.setRcpts(new ArrayList<>(List.of("one@example.net")));
        envelope.setFile(file.toString());
        Session session = new Session().setUID(uid);
        session.addEnvelope(envelope);
        RelaySession relay = new RelaySession(session).setProtocol("mx");
        // Rows are listed in creation order.
        database.enqueue(QueueItem.restore(uid, created++, relay).readyAt(NOW - 100));
        database.setOwner(uid, owner);
    }

    private Path file(String name) throws Exception {
        return Files.writeString(directory.resolve(name), "Subject: test\r\n\r\nbody\r\n");
    }
}
