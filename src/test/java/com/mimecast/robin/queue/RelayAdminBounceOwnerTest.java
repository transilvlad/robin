package com.mimecast.robin.queue;

import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.SmtpResponses;
import com.mimecast.robin.smtp.session.Session;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * An administrator bounce is left to the node that owns the item, since only that node holds the
 * message's files.
 */
class RelayAdminBounceOwnerTest {

    @Test
    void anItemAnotherNodeOwnsIsLeftToThatNode() {
        OwnedQueue database = new OwnedQueue("node-a", Map.of("theirs", "node-b"));
        PersistentQueue<RelaySession> queue = new PersistentQueue<>(database);
        RelaySession relay = relay("theirs");
        queue.enqueue(relay);

        assertEquals(RelayDequeue.AdminBounce.OTHER_NODE,
                new RelayDequeue(queue).bounceByAdmin(relay.getUID(), SmtpResponses.QUEUE_ADMIN_BOUNCE_554));

        QueueItem<RelaySession> item = queue.getByUID(relay.getUID());
        assertEquals(QueueItemState.READY, item.getState(), "The item is not claimed");
        assertNull(item.getClaimOwner());
        assertEquals(1, queue.size(), "No notification is queued");
    }

    @Test
    void anItemThisNodeOwnsIsBounced() {
        OwnedQueue database = new OwnedQueue("node-a", Map.of("ours", "node-a"));
        PersistentQueue<RelaySession> queue = new PersistentQueue<>(database);
        RelaySession relay = relay("ours");
        queue.enqueue(relay);

        assertEquals(RelayDequeue.AdminBounce.BOUNCED,
                new RelayDequeue(queue).bounceByAdmin(relay.getUID(), SmtpResponses.QUEUE_ADMIN_BOUNCE_554));
        assertEquals(QueueItemState.DEAD, queue.getByUID(relay.getUID()).getState());
    }

    @Test
    void anItemAdoptedElsewhereBeforeItIsClaimedIsLeftToItsNewOwner() {
        OwnedQueue database = new OwnedQueue("node-a", new HashMap<>(Map.of("moved", "node-a")));
        database.adoptedOnClaim = "node-b";
        PersistentQueue<RelaySession> queue = new PersistentQueue<>(database);
        RelaySession relay = relay("moved");
        queue.enqueue(relay);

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

    /**
     * In-memory queue whose items report the owners a shared SQL table would record.
     */
    private static class OwnedQueue extends InMemoryQueueDatabase<RelaySession> {
        private final String nodeId;
        private final Map<String, String> owners;
        // Owner another node takes the item for just before this node claims it.
        private String adoptedOnClaim;

        OwnedQueue(String nodeId, Map<String, String> owners) {
            this.nodeId = nodeId;
            this.owners = owners;
        }

        @Override
        public String getNodeId() {
            return nodeId;
        }

        @Override
        public synchronized QueueItem<RelaySession> getByUID(String uid) {
            return withOwner(super.getByUID(uid));
        }

        @Override
        public synchronized QueueItem<RelaySession> claimByUID(String uid, String consumerId, long claimUntil) {
            if (adoptedOnClaim != null) {
                owners.put(super.getByUID(uid).getPayload().getSession().getUID(), adoptedOnClaim);
            }
            return withOwner(super.claimByUID(uid, consumerId, claimUntil));
        }

        private QueueItem<RelaySession> withOwner(QueueItem<RelaySession> item) {
            if (item != null && item.getPayload() != null && item.getPayload().getSession() != null) {
                item.setOwnerNode(owners.get(item.getPayload().getSession().getUID()));
            }
            return item;
        }
    }
}
