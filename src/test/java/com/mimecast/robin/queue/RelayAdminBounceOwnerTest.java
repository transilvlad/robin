package com.mimecast.robin.queue;

import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.SmtpResponses;
import com.mimecast.robin.smtp.session.Session;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * An administrator bounce is left to the node that owns the item, since only that node holds the
 * message's files.
 */
class RelayAdminBounceOwnerTest {

    @Test
    void anItemAnotherNodeOwnsIsLeftToThatNode() {
        NodeOwnedQueueDatabase database = new NodeOwnedQueueDatabase("node-a");
        PersistentQueue<RelaySession> queue = new PersistentQueue<>(database);
        RelaySession relay = relay("theirs");
        queue.enqueue(relay);
        database.setOwner(relay.getUID(), "node-b");

        assertEquals(RelayDequeue.AdminBounce.OTHER_NODE,
                new RelayDequeue(queue).bounceByAdmin(relay.getUID(), SmtpResponses.QUEUE_ADMIN_BOUNCE_554));

        QueueItem<RelaySession> item = queue.getByUID(relay.getUID());
        assertEquals(QueueItemState.READY, item.getState(), "The item is not claimed");
        assertNull(item.getClaimOwner());
        assertEquals(1, queue.size(), "No notification is queued");
    }

    @Test
    void anItemThisNodeOwnsIsBounced() {
        PersistentQueue<RelaySession> queue = new PersistentQueue<>(new NodeOwnedQueueDatabase("node-a"));
        RelaySession relay = relay("ours");
        queue.enqueue(relay);

        assertEquals(RelayDequeue.AdminBounce.BOUNCED,
                new RelayDequeue(queue).bounceByAdmin(relay.getUID(), SmtpResponses.QUEUE_ADMIN_BOUNCE_554));
        assertEquals(QueueItemState.DEAD, queue.getByUID(relay.getUID()).getState());
    }

    @Test
    void anItemAdoptedElsewhereBeforeItIsClaimedIsLeftToItsNewOwner() {
        NodeOwnedQueueDatabase database = new NodeOwnedQueueDatabase("node-a");
        PersistentQueue<RelaySession> queue = new PersistentQueue<>(database);
        RelaySession relay = relay("moved");
        queue.enqueue(relay);
        database.takenFirstBy(relay.getUID(), "node-b");

        assertEquals(RelayDequeue.AdminBounce.OTHER_NODE,
                new RelayDequeue(queue).bounceByAdmin(relay.getUID(), SmtpResponses.QUEUE_ADMIN_BOUNCE_554));

        QueueItem<RelaySession> item = queue.getByUID(relay.getUID());
        assertEquals("node-b", item.getOwnerNode());
        assertEquals(QueueItemState.READY, item.getState(), "The claim is released");
        assertNull(item.getClaimOwner());
        assertEquals(0, item.getRetryCount());
        assertEquals(1, queue.size(), "No notification is queued");
    }

    private static RelaySession relay(String uid) {
        Session session = new Session().setUID(uid);
        MessageEnvelope envelope = new MessageEnvelope();
        envelope.setMail("");
        envelope.setRcpts(new ArrayList<>(List.of("one@example.net")));
        session.addEnvelope(envelope);
        return new RelaySession(session).setProtocol("mx");
    }
}
