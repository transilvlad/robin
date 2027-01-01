package com.mimecast.robin.queue;

import com.mimecast.robin.main.Config;
import com.mimecast.robin.mx.MXDelivery;
import com.mimecast.robin.queue.bounce.BounceMessageGenerator;
import com.mimecast.robin.queue.relay.DovecotLdaClient;
import com.mimecast.robin.smtp.EmailDelivery;
import com.mimecast.robin.storage.S3Delivery;
import com.mimecast.robin.storage.StalwartDirectDelivery;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.transaction.EnvelopeTransactionList;
import com.mimecast.robin.smtp.transaction.Transaction;
import com.mimecast.robin.storage.PooledLmtpDelivery;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Processes claimed relay queue items.
 */
public class RelayDequeue {
    private static final Logger log = LogManager.getLogger(RelayDequeue.class);
    private static final AtomicLong RESCHEDULE_COUNT = new AtomicLong(0);

    private final PersistentQueue<RelaySession> queue;
    private final PooledLmtpDelivery pooledLmtpDelivery;
    private final StalwartDirectDelivery stalwartDirectDelivery;
    private final S3Delivery s3Delivery = new S3Delivery();

    public RelayDequeue(PersistentQueue<RelaySession> queue) {
        this(queue, new PooledLmtpDelivery(), new StalwartDirectDelivery());
    }

    RelayDequeue(PersistentQueue<RelaySession> queue, PooledLmtpDelivery pooledLmtpDelivery) {
        this(queue, pooledLmtpDelivery, new StalwartDirectDelivery());
    }

    RelayDequeue(PersistentQueue<RelaySession> queue, PooledLmtpDelivery pooledLmtpDelivery,
                 StalwartDirectDelivery stalwartDirectDelivery) {
        this.queue = queue;
        this.pooledLmtpDelivery = pooledLmtpDelivery;
        this.stalwartDirectDelivery = stalwartDirectDelivery;
    }

    /**
     * Processes one claimed queue item and returns a deferred mutation result.
     */
    public RelayQueueWorkResult processClaimedItem(QueueItem<RelaySession> queueItem, long currentEpochSeconds) {
        return processClaimedItem(queueItem, currentEpochSeconds, null);
    }

    /**
     * Counts an attempt of a claimed queue item whose destination is not responding, without trying
     * it: the attempt fails temporarily with the given reason, so the item follows its retry
     * schedule, and expires and bounces, as if it had been tried.
     *
     * @param reason Temporary failure reply recorded for the attempt.
     */
    public RelayQueueWorkResult suspendClaimedItem(QueueItem<RelaySession> queueItem, long currentEpochSeconds,
                                                   String reason) {
        return processClaimedItem(queueItem, currentEpochSeconds, reason);
    }

    private RelayQueueWorkResult processClaimedItem(QueueItem<RelaySession> queueItem, long currentEpochSeconds,
                                                    String suspendedReason) {
        RelaySession relaySession = queueItem != null ? queueItem.getPayload() : null;
        if (queueItem == null) {
            return new RelayQueueWorkResult(null, List.of(), List.of());
        }
        if (relaySession == null || relaySession.getSession() == null) {
            return new RelayQueueWorkResult(QueueMutation.acknowledge(queueItem), List.of(), List.of());
        }

        if (relaySession.getOwedNotificationError() != null) {
            return notifyOwed(queueItem, relaySession);
        }
        long maximumAge = RetryScheduler.getMaxAgeSeconds();
        if (maximumAge > 0 && currentEpochSeconds - queueItem.getCreatedAtEpochSeconds() >= maximumAge) {
            return expireClaimedItem(queueItem);
        }
        relaySession.getSession().getSessionTransactionList().clear();
        logSessionInfo(relaySession);
        if (suspendedReason != null) {
            relaySession.getSession().getSessionTransactionList().addTransaction("SMTP", suspendedReason, true);
        } else if (messageFilesMissing(relaySession)) {
            // Counted as a failed attempt without connecting, as the server could only be left before
            // DATA. The files may come back with their storage or from a backup.
            relaySession.getSession().getSessionTransactionList()
                    .addTransaction("QUEUE", "451 4.3.0 Message file is missing", true);
        } else {
            attemptDelivery(relaySession);
        }

        List<RecipientFailure> permanent = permanentRecipients(relaySession);
        if (!permanent.isEmpty() && allRecipientsPermanent(relaySession, permanent)) {
            return deadSession(queueItem, relaySession, List.of(), deriveLastError(relaySession));
        }
        // A recipient whose notification could not be prepared stays queued like a temporary failure.
        PreparedNotifications prepared = prepareNotifications(relaySession, permanent);
        List<RecipientFailure> terminal = new ArrayList<>(permanent);
        terminal.removeAll(prepared.unprepared());
        List<RelaySession> notifications = new ArrayList<>(prepared.sessions());
        try {
            return finishDelivery(queueItem, relaySession, currentEpochSeconds, terminal, notifications);
        } catch (RuntimeException e) {
            deleteEnvelopeFiles(notificationFiles(notifications));
            throw e;
        }
    }

    private RelayQueueWorkResult finishDelivery(QueueItem<RelaySession> queueItem, RelaySession relaySession,
                                               long currentEpochSeconds, List<RecipientFailure> permanent,
                                               List<RelaySession> notifications) {
        if (!permanent.isEmpty()) {
            Set<RecipientFailure> terminal = new LinkedHashSet<>(permanent);
            for (MessageEnvelope envelope : relaySession.getSession().getEnvelopes()) {
                if (envelope.getRcpts() != null) {
                    envelope.setRcpts(new ArrayList<>(envelope.getRcpts().stream()
                            .filter(recipient -> !terminal.contains(new RecipientFailure(envelope, recipient))).toList()));
                }
            }
        }
        RelayDeliveryResult result = processDeliveryResults(relaySession);
        List<Path> cleanupPaths = collectCleanupPaths(result.getSuccessfulEnvelopes());
        log.info("Session processed: uid={}, removedEnvelopes={}, remainingEnvelopes={}",
                relaySession.getSession().getUID(), result.getRemovedCount(), result.getRemainingCount());

        queueItem.setPayload(relaySession).setRetryCount(relaySession.getRetryCount());

        if (relaySession.getSession().getEnvelopes().isEmpty()) {
            return new RelayQueueWorkResult(QueueMutation.acknowledge(queueItem), notifications, cleanupPaths);
        }

        if (relaySession.getRetryCount() < relaySession.getMaxRetryCount()
                && relaySession.getRetryCount() < RetryScheduler.getTotalRetries()) {
            RelayQueueWorkResult retry = retrySession(queueItem, relaySession, currentEpochSeconds, cleanupPaths);
            notifications.addAll(retry.newItems());
            return new RelayQueueWorkResult(retry.mutation(), notifications, retry.cleanupPaths());
        }

        String lastError = deriveLastError(relaySession);
        RelayQueueWorkResult dead = deadSession(queueItem, relaySession, cleanupPaths, lastError);
        notifications.addAll(dead.newItems());
        return new RelayQueueWorkResult(dead.mutation(), notifications, dead.cleanupPaths());
    }

    record RecipientFailure(MessageEnvelope envelope, String recipient) {}

    private boolean smtp(RelaySession relay) {
        return "esmtp".equalsIgnoreCase(relay.getProtocol()) || "smtp".equalsIgnoreCase(relay.getProtocol())
                || "mx".equalsIgnoreCase(relay.getProtocol());
    }

    private Set<String> confirmedRecipients(MessageEnvelope envelope, EnvelopeTransactionList transactions, boolean smtp) {
        Set<String> confirmed = new LinkedHashSet<>();
        if (smtp && !transactions.isMessageCommitted()) return confirmed;
        List<Transaction> replies = smtp ? transactions.getRcpt() : transactions.getLmtp();
        if (smtp && replies.isEmpty()) confirmed.addAll(envelope.getRcpts());
        for (Transaction reply : replies) {
            if (!reply.isError() && reply.getResponseCode().startsWith("2") && reply.getAddress() != null) {
                confirmed.add(reply.getAddress());
            }
        }
        return confirmed;
    }

    private List<RecipientFailure> permanentRecipients(RelaySession relay) {
        boolean smtp = smtp(relay);
        boolean lmtp = "lmtp".equalsIgnoreCase(relay.getProtocol());
        if (!smtp && !lmtp) return List.of();
        List<RecipientFailure> failures = new ArrayList<>();
        var session = relay.getSession();
        var globalErrors = session.getSessionTransactionList().getErrors();
        // Only a domain that takes no mail fails for good before MAIL: a server's refusal there, of the
        // connection, EHLO, STARTTLS or AUTH, is about the server, which another one or a later try may not repeat.
        boolean globalPermanent = !globalErrors.isEmpty()
                && globalErrors.stream().allMatch(error -> error.getCommand().equalsIgnoreCase("DNS")
                && error.getResponseCode().startsWith("5"));
        var transactions = session.getSessionTransactionList().getEnvelopes();
        for (int i = 0; i < session.getEnvelopes().size(); i++) {
            var envelope = session.getEnvelopes().get(i);
            if (envelope.getRcpts() == null) continue;
            Set<String> recipients = new LinkedHashSet<>(envelope.getRcpts());
            var tx = i < transactions.size() ? transactions.get(i) : new EnvelopeTransactionList();
            Set<String> terminal = new LinkedHashSet<>();
            Set<String> confirmed = confirmedRecipients(envelope, tx, smtp);
            List<Transaction> recipientReplies = new ArrayList<>(tx.getRcpt());
            if (lmtp) recipientReplies.addAll(tx.getLmtp());
            for (Transaction reply : recipientReplies) {
                if (reply.isError() && reply.getResponseCode().startsWith("5") && reply.getAddress() != null) {
                    terminal.add(reply.getAddress());
                }
            }
            boolean mailPermanent = tx.getMail() != null && tx.getMail().isError()
                    && tx.getMail().getResponseCode().startsWith("5");
            boolean contentPermanent = (smtp || tx.getLmtp().isEmpty()) && tx.getTransactions().stream()
                    .anyMatch(reply -> (reply.getCommand().equalsIgnoreCase("DATA")
                            || reply.getCommand().equalsIgnoreCase("BDAT")) && reply.isError()
                            && reply.getResponseCode().startsWith("5"));
            if (contentPermanent) {
                if (tx.getRcpt().isEmpty()) {
                    terminal.addAll(envelope.getRcpts());
                } else {
                    for (Transaction admission : tx.getRcpt()) {
                        if (!admission.isError() && admission.getResponseCode().startsWith("2")) {
                            terminal.add(admission.getAddress());
                        }
                    }
                }
            }
            boolean legacyPermanent = !tx.getErrors().isEmpty() && tx.getErrors().stream()
                    .allMatch(reply -> reply.getResponseCode().startsWith("5"))
                    && tx.getRcpt().stream().allMatch(reply -> reply.getAddress() == null)
                    && tx.getLmtp().stream().allMatch(reply -> reply.getAddress() == null);
            if (mailPermanent || globalPermanent || legacyPermanent) terminal.addAll(envelope.getRcpts());
            terminal.removeAll(confirmed);
            for (String recipient : terminal) {
                if (recipients.contains(recipient)) failures.add(new RecipientFailure(envelope, recipient));
            }
        }
        return failures;
    }

    private boolean allRecipientsPermanent(RelaySession relay, List<RecipientFailure> failures) {
        Set<RecipientFailure> terminal = new LinkedHashSet<>(failures);
        for (var envelope : relay.getSession().getEnvelopes()) {
            if (envelope.getRcpts() == null || envelope.getRcpts().isEmpty()) return false;
            for (String recipient : envelope.getRcpts()) {
                if (!terminal.contains(new RecipientFailure(envelope, recipient))) return false;
            }
        }
        return true;
    }

    record PreparedNotifications(List<RelaySession> sessions, List<RecipientFailure> unprepared) {}

    /**
     * Checks whether senders are notified of what an item did not deliver, also when an administrator bounces it.
     * <p>A message queued for S3 storage notifies as s3.json5 says, whatever the relay does: its recipients may
     * well have got it.
     */
    private static boolean notifies(RelaySession relay) {
        return "s3".equalsIgnoreCase(relay.getProtocol()) ? Config.getServer().getS3().isBounce()
                : Config.getServer().getRelay().getBooleanProperty("bounce", true);
    }

    /**
     * Prepares one notification per envelope, listing each of its failed recipients (RFC 3464), so
     * a sender gets one notice for a message, not one per recipient. Failures are reported instead
     * of thrown: a thrown exception leaves the item claimed, so reclaiming it re-delivers recipients
     * that already accepted the message and an expired item could never be retired.
     */
    private PreparedNotifications prepareNotifications(RelaySession relay, List<RecipientFailure> failures) {
        List<RelaySession> sessions = new ArrayList<>();
        List<RecipientFailure> unprepared = new ArrayList<>();
        if (!notifies(relay)) {
            return new PreparedNotifications(sessions, unprepared);
        }
        Map<MessageEnvelope, List<RecipientFailure>> byEnvelope = new IdentityHashMap<>();
        List<List<RecipientFailure>> groups = new ArrayList<>();
        for (RecipientFailure failure : failures) {
            byEnvelope.computeIfAbsent(failure.envelope(), envelope -> {
                List<RecipientFailure> group = new ArrayList<>();
                groups.add(group);
                return group;
            }).add(failure);
        }
        for (List<RecipientFailure> group : groups) {
            try {
                RelaySession notification = createBounceSession(relay, group.getFirst().envelope(),
                        group.stream().map(RecipientFailure::recipient).toList());
                if (notification != null) sessions.add(notification);
            } catch (RuntimeException e) {
                log.error("Delivery status notification not prepared, keeping recipients queued: uid={}, recipients={}, error={}",
                        relay.getSession().getUID(), group.size(), e.getMessage());
                unprepared.addAll(group);
            }
        }
        return new PreparedNotifications(sessions, unprepared);
    }

    /**
     * Outcome of an administrator bounce.
     */
    public enum AdminBounce {
        /** Dead-lettered, with a notification queued for every remaining recipient. */
        BOUNCED,
        /** Missing, dead or being delivered by a worker; left untouched. */
        NOT_READY,
        /** A notification could not be prepared; nothing was sent and the item stays queued. */
        NOT_NOTIFIED,
        /** Owned by another node, which holds its files; left untouched. */
        OTHER_NODE
    }

    /**
     * Bounces a queued item on an administrator's request.
     *
     * <p>The item is claimed first, so a message a worker is delivering is never dead-lettered
     * under it. Every remaining recipient's sender then gets a delivery status notification, and
     * the notifications and the dead item are committed in one mutation batch. If any notification
     * cannot be prepared, the prepared ones are discarded and the claim is released unchanged.
     * An item another node owns is left to that node, since only it can read the message.
     */
    public AdminBounce bounceByAdmin(String uid, String reason) {
        QueueItem<RelaySession> stored = queue.getByUID(uid);
        if (stored != null && isOtherNodes(stored)) {
            return AdminBounce.OTHER_NODE;
        }
        QueueItem<RelaySession> item = queue.claimByUID(uid, PersistentQueue.ItemClaim.ADMIN_BOUNCE);
        if (item == null) {
            return AdminBounce.NOT_READY;
        }
        if (isOtherNodes(item)) {
            // Adopted by another node since it was looked up; the claim keeps it there now.
            releaseAdminClaim(item);
            return AdminBounce.OTHER_NODE;
        }
        RelayQueueWorkResult result;
        try (var context = QueueLogContext.enter(item)) {
            result = bounceClaimedItem(item, reason);
        } catch (RuntimeException e) {
            releaseAdminClaim(item);
            throw e;
        }
        Set<String> stale = queue.applyMutations(new QueueMutationBatch<>(
                List.of(result.mutation().withDerivedItems(result.newItems())), List.of()));
        if (stale.contains(uid)) {
            deleteEnvelopeFiles(notificationFiles(result.newItems()));
            // Only discarded notifications are cleaned up here; the item's own files stay queued.
            deleteEnvelopeFiles(result.cleanupPaths());
            log.warn("Administrator bounce not applied, the claim expired first: item={}", uid);
            return AdminBounce.NOT_READY;
        }
        deleteEnvelopeFiles(result.cleanupPaths());
        if (result.mutation().type() != QueueMutationType.DEAD) {
            return AdminBounce.NOT_NOTIFIED;
        }
        log.info("Bounced by administrator: item={}, notifications={}", uid, result.newItems().size());
        return AdminBounce.BOUNCED;
    }

    /**
     * Builds the outcome of an administrator bounce for a claimed item without committing it.
     * The work happens on a copy of the payload, so releasing the claim stores the item as it was.
     */
    RelayQueueWorkResult bounceClaimedItem(QueueItem<RelaySession> item, String reason) {
        RelaySession original = item.getPayload();
        if (original == null || original.getSession() == null) {
            return new RelayQueueWorkResult(QueueMutation.dead(item, reason), List.of(), List.of());
        }
        RelaySession session = (RelaySession) QueuePayloadCodec.deserialize(QueuePayloadCodec.serialize(original));
        session.getSession().getSessionTransactionList().clear();
        session.getSession().getSessionTransactionList().addTransaction("QUEUE", reason, true);

        List<RecipientFailure> failures = new ArrayList<>();
        for (MessageEnvelope envelope : session.getSession().getEnvelopes()) {
            if (envelope != null && envelope.getRcpts() != null) {
                for (String recipient : new LinkedHashSet<>(envelope.getRcpts())) {
                    failures.add(new RecipientFailure(envelope, recipient));
                }
            }
        }
        PreparedNotifications prepared = prepareNotifications(session, failures);
        if (!prepared.unprepared().isEmpty()) {
            List<Path> discarded = notificationFiles(prepared.sessions());
            log.error("Administrator bounce not applied, notifications could not be prepared: item={}, pending={}",
                    item.getUid(), prepared.unprepared().size());
            return new RelayQueueWorkResult(QueueMutation.reschedule(item, item.getNextAttemptAtEpochSeconds(),
                    item.getLastError()), List.of(), discarded);
        }
        item.setPayload(session.owesNoNotifications()).setRetryCount(session.getRetryCount()).dead(reason);
        return new RelayQueueWorkResult(QueueMutation.dead(item, reason), prepared.sessions(), List.of());
    }

    RelayQueueWorkResult expireClaimedItem(QueueItem<RelaySession> item) {
        RelaySession session = item.getPayload();
        if (session == null || session.getSession() == null) {
            return new RelayQueueWorkResult(QueueMutation.acknowledge(item), List.of(), List.of());
        }
        if (session.getOwedNotificationError() != null) {
            return notifyOwed(item, session);
        }
        session.getSession().getSessionTransactionList().clear();
        String error = "554 5.4.7 Delivery time expired";
        session.getSession().getSessionTransactionList().addTransaction("QUEUE", error, true);
        return deadSession(item, session, List.of(), error);
    }

    /**
     * Prepares the notifications still owed for an item whose delivery has ended, each giving why
     * its recipient failed, without delivering it again.
     */
    private RelayQueueWorkResult notifyOwed(QueueItem<RelaySession> item, RelaySession session) {
        String error = session.getOwedNotificationError();
        session.getSession().getSessionTransactionList().clear();
        // Given for a recipient without a reason of its own.
        session.getSession().getSessionTransactionList().addTransaction("QUEUE", error, true);
        return deadSession(item, session, List.of(), error);
    }

    private RelayQueueWorkResult deadSession(QueueItem<RelaySession> item, RelaySession session,
                                            List<Path> cleanupPaths, String error) {
        PreparedNotifications prepared = notifies(session)
                ? generateBounces(session) : new PreparedNotifications(List.of(), List.of());
        if (!prepared.unprepared().isEmpty()) {
            return awaitNotifications(item, session, cleanupPaths, prepared, error);
        }
        item.setPayload(session.owesNoNotifications()).setRetryCount(session.getRetryCount()).dead(error);
        return new RelayQueueWorkResult(QueueMutation.dead(item, error), prepared.sessions(), cleanupPaths);
    }

    /**
     * Enqueues the prepared notifications and retires their recipients, keeping only recipients
     * whose notification is still owed. Dead-lettering now would lose those notifications.
     * <p>The item is not delivered again: its later claims only prepare the owed notifications,
     * waiting longer each time as the retry schedule does, so a store that stays unwritable is not
     * tried every minute.
     */
    private RelayQueueWorkResult awaitNotifications(QueueItem<RelaySession> item, RelaySession session,
                                                   List<Path> cleanupPaths, PreparedNotifications prepared,
                                                   String error) {
        Set<RecipientFailure> owed = new LinkedHashSet<>(prepared.unprepared());
        // Read before envelopes are retired, which moves those left.
        List<String> reasons = new ArrayList<>(owed.size());
        for (RecipientFailure failure : owed) {
            reasons.add(session.getRejection(failure.envelope(), failure.recipient()));
        }
        List<MessageEnvelope> retired = new ArrayList<>();
        for (MessageEnvelope envelope : session.getSession().getEnvelopes()) {
            if (envelope.getRcpts() != null) {
                envelope.setRcpts(new ArrayList<>(envelope.getRcpts().stream()
                        .filter(recipient -> owed.contains(new RecipientFailure(envelope, recipient))).toList()));
            }
            if (envelope.getRcpts() == null || envelope.getRcpts().isEmpty()) retired.add(envelope);
        }
        session.getSession().getEnvelopes().removeAll(retired);
        List<Path> paths = new ArrayList<>(cleanupPaths);
        paths.addAll(collectCleanupPaths(retired));
        List<RelaySession.OwedRecipient> recipients = new ArrayList<>(owed.size());
        int index = 0;
        for (RecipientFailure failure : owed) {
            int envelope = session.getSession().getEnvelopes().indexOf(failure.envelope());
            String reason = reasons.get(index++);
            if (envelope >= 0) recipients.add(new RelaySession.OwedRecipient(envelope, failure.recipient(), reason));
        }
        // A retry keeps the error delivery ended with, not the one given for its notifications.
        String ended = session.getOwedNotificationError() != null ? session.getOwedNotificationError() : error;
        int attempts = session.getNotificationAttempts() + 1;
        session.owesNotifications(ended, attempts, recipients);
        item.setPayload(session).setRetryCount(session.getRetryCount());
        RESCHEDULE_COUNT.incrementAndGet();
        int wait = RetryScheduler.getNextRetry(Math.min(attempts, RetryScheduler.getTotalRetries()));
        long nextAttempt = java.time.Instant.now().getEpochSecond() + Math.max(1, wait);
        return new RelayQueueWorkResult(QueueMutation.reschedule(item, nextAttempt, ended),
                prepared.sessions(), paths);
    }

    int countRecipients(RelaySession relaySession) {
        int count = 0;
        if (relaySession.getSession().getEnvelopes() != null) {
            for (MessageEnvelope envelope : relaySession.getSession().getEnvelopes()) {
                if (envelope != null && envelope.getRcpts() != null) {
                    count += envelope.getRcpts().size();
                }
            }
        }
        return count;
    }

    /**
     * Checks whether no message of the session can be read, as the file of each is not on disk.
     * A session that still has a message that can be read is attempted, to deliver that one.
     */
    private boolean messageFilesMissing(RelaySession relaySession) {
        List<MessageEnvelope> envelopes = relaySession.getSession().getEnvelopes();
        if (envelopes.isEmpty()
                || !envelopes.stream().allMatch(envelope -> envelope != null && envelope.hasMissingMessageFile())) {
            return false;
        }
        log.error("Message file is missing, delivery not attempted: uid={}, files={}",
                relaySession.getSession().getUID(), envelopes.stream().map(MessageEnvelope::getFile).toList());
        return true;
    }

    void attemptDelivery(RelaySession relaySession) {
        try {
            if ("dovecot-lda".equalsIgnoreCase(relaySession.getProtocol())) {
                new DovecotLdaClient(relaySession).send();
            } else if ("lmtp".equalsIgnoreCase(relaySession.getProtocol())) {
                pooledLmtpDelivery.deliver(relaySession.getSession(), 1, 0);
            } else if ("stalwart-direct".equalsIgnoreCase(relaySession.getProtocol())) {
                stalwartDirectDelivery.deliver(relaySession.getSession(), 1, 0);
            } else if ("s3".equalsIgnoreCase(relaySession.getProtocol())) {
                s3Delivery.deliver(relaySession.getSession(), relaySession.getMailbox());
            } else if ("mx".equalsIgnoreCase(relaySession.getProtocol())) {
                new MXDelivery().deliver(relaySession.getSession());
            } else {
                new EmailDelivery(relaySession.getSession()).send();
            }
        } catch (Exception e) {
            log.error("Delivery failed for session uid={}: {}",
                    relaySession.getSession().getUID(), e.getMessage());
        }
    }

    RelayDeliveryResult processDeliveryResults(RelaySession relaySession) {
        List<EnvelopeTransactionList> transactions =
                relaySession.getSession().getSessionTransactionList().getEnvelopes();
        List<MessageEnvelope> successfulEnvelopes = new ArrayList<>();
        List<EnvelopeTransactionList> successfulTransactions = new ArrayList<>();

        List<MessageEnvelope> envelopes = relaySession.getSession().getEnvelopes();
        // A session that ends before its first envelope, refused or suspended, has no envelope transactions.
        if (!transactions.isEmpty() && transactions.size() != envelopes.size()) {
            log.error("Transaction/envelope size mismatch: txCount={}, envCount={}, uid={}",
                    transactions.size(), envelopes.size(), relaySession.getSession().getUID());
        }

        for (int i = 0; i < Math.min(transactions.size(), envelopes.size()); i++) {
            EnvelopeTransactionList txList = transactions.get(i);
            MessageEnvelope envelope = envelopes.get(i);

            boolean smtp = smtp(relaySession);
            boolean lmtp = "lmtp".equalsIgnoreCase(relaySession.getProtocol());
            Set<String> confirmed = confirmedRecipients(envelope, txList, smtp);
            if (envelope.getRcpts().isEmpty()) {
                successfulEnvelopes.add(envelope);
                successfulTransactions.add(txList);
            } else if (smtp && txList.isMessageCommitted()
                    || lmtp && !txList.getLmtp().isEmpty()) {
                envelope.setRcpts(new ArrayList<>(envelope.getRcpts().stream()
                        .filter(recipient -> !confirmed.contains(recipient)).toList()));
                if (envelope.getRcpts().isEmpty()) {
                    successfulEnvelopes.add(envelope);
                    successfulTransactions.add(txList);
                }
            } else if (!smtp && (!lmtp || txList.getRcpt().isEmpty())) {
                if (txList.getErrors().isEmpty()) {
                    successfulEnvelopes.add(envelope);
                    successfulTransactions.add(txList);
                } else {
                    List<String> failed = txList.getFailedRecipients().stream().filter(envelope.getRcpts()::contains).toList();
                    if (!failed.isEmpty()) envelope.setRcpts(new ArrayList<>(failed));
                }
            }
        }

        relaySession.getSession().getEnvelopes().removeAll(successfulEnvelopes);
        transactions.removeAll(successfulTransactions);

        return new RelayDeliveryResult(
                successfulEnvelopes.size(),
                relaySession.getSession().getEnvelopes().size(),
                successfulEnvelopes
        );
    }

    private boolean isOtherNodes(QueueItem<RelaySession> item) {
        return item.getOwnerNode() != null && !item.getOwnerNode().equals(queue.getNodeId());
    }

    /**
     * Returns an item claimed for an administrator bounce to the queue unchanged.
     */
    private void releaseAdminClaim(QueueItem<RelaySession> item) {
        queue.applyMutations(new QueueMutationBatch<>(List.of(QueueMutation.reschedule(
                item, item.getNextAttemptAtEpochSeconds(), item.getLastError())), List.of()));
    }

    /**
     * Files of the given notifications' envelopes.
     */
    static List<Path> notificationFiles(List<RelaySession> notifications) {
        List<Path> paths = new ArrayList<>();
        for (RelaySession notification : notifications) {
            if (notification != null && notification.getSession() != null) {
                paths.addAll(collectCleanupPaths(notification.getSession().getEnvelopes()));
            }
        }
        return paths;
    }

    static List<Path> collectCleanupPaths(List<MessageEnvelope> successfulEnvelopes) {
        List<Path> paths = new ArrayList<>();
        for (MessageEnvelope envelope : successfulEnvelopes) {
            if (envelope != null && envelope.getFile() != null) {
                paths.add(Path.of(envelope.getFile()));
            }
        }
        return paths;
    }

    void cleanupSuccessfulEnvelopes(List<MessageEnvelope> successfulEnvelopes) {
        deleteEnvelopeFiles(collectCleanupPaths(successfulEnvelopes));
    }

    void deleteEnvelopeFiles(List<Path> paths) {
        for (Path path : paths) {
            if (path == null) {
                continue;
            }
            try {
                Files.deleteIfExists(path);
            } catch (IOException e) {
                log.error("Failed to delete envelope file: {}, error={}", path, e.getMessage());
            }
        }
    }

    RelayQueueWorkResult retrySession(QueueItem<RelaySession> queueItem, RelaySession relaySession,
                                      long currentEpochSeconds, List<Path> cleanupPaths) {
        if (relaySession.getRetryCount() >= relaySession.getMaxRetryCount()
                || relaySession.getRetryCount() >= RetryScheduler.getTotalRetries()) {
            return deadSession(queueItem, relaySession, cleanupPaths, deriveLastError(relaySession));
        }
        relaySession.bumpRetryCount();
        int waitSeconds = RetryScheduler.getNextRetry(relaySession.getRetryCount());
        if (waitSeconds < 0) {
            return deadSession(queueItem, relaySession, cleanupPaths, deriveLastError(relaySession));
        }
        long nextAttempt = currentEpochSeconds + waitSeconds;
        long maximumAge = RetryScheduler.getMaxAgeSeconds();
        if (maximumAge > 0) {
            long age = Math.max(0, currentEpochSeconds - queueItem.getCreatedAtEpochSeconds());
            nextAttempt = currentEpochSeconds + Math.min(waitSeconds, Math.max(0, maximumAge - age));
        }
        queueItem.setPayload(relaySession).setRetryCount(relaySession.getRetryCount());
        RESCHEDULE_COUNT.incrementAndGet();
        return new RelayQueueWorkResult(
                QueueMutation.reschedule(queueItem, nextAttempt, deriveLastError(relaySession)),
                List.of(),
                cleanupPaths
        );
    }

    public static long getRescheduleCount() {
        return RESCHEDULE_COUNT.get();
    }

    PreparedNotifications generateBounces(RelaySession relaySession) {
        List<RecipientFailure> failures = new ArrayList<>();
        List<MessageEnvelope> remainingEnvelopes = relaySession.getSession().getEnvelopes();
        for (MessageEnvelope envelope : remainingEnvelopes) {
            if (envelope != null && envelope.getRcpts() != null) {
                for (String recipient : new LinkedHashSet<>(envelope.getRcpts())) {
                    failures.add(new RecipientFailure(envelope, recipient));
                }
            }
        }
        PreparedNotifications bounces = prepareNotifications(relaySession, failures);

        log.warn("Max retries reached: uid={}, generatedBounces={}, pendingBounces={}",
                relaySession.getSession().getUID(), bounces.sessions().size(), bounces.unprepared().size());
        return bounces;
    }

    RelaySession createBounceSession(RelaySession originalSession, MessageEnvelope envelope, List<String> recipients) {
        RelaySession bounceSession = new BounceMessageGenerator(originalSession, envelope, recipients).toRelaySession();
        if (bounceSession == null) {
            return null;
        }
        if (!QueueFiles.persistEnvelopeFiles(bounceSession)) {
            deleteEnvelopeFiles(collectCleanupPaths(bounceSession.getSession().getEnvelopes()));
            throw new IllegalStateException("Failed to persist delivery status notification before enqueue");
        }
        return bounceSession;
    }

    private void logSessionInfo(RelaySession relaySession) {
        int envelopesCount = relaySession.getSession().getEnvelopes() != null
                ? relaySession.getSession().getEnvelopes().size() : 0;
        int recipientsCount = countRecipients(relaySession);

        log.info("Processing session: uid={}, protocol={}, retryCount={}, envelopes={}, recipients={}",
                relaySession.getSession().getUID(), relaySession.getProtocol(),
                relaySession.getRetryCount(), envelopesCount, recipientsCount);
    }

    private String deriveLastError(RelaySession relaySession) {
        var envelopes = relaySession.getSession().getEnvelopes();
        for (int i = envelopes.size() - 1; i >= 0; i--) {
            var envelope = envelopes.get(i);
            if (envelope.getRcpts() != null && !envelope.getRcpts().isEmpty()) {
                return relaySession.getRejection(envelope, envelope.getRcpts().getLast());
            }
        }
        var transactions = relaySession.getSession().getSessionTransactionList();
        for (int i = transactions.getEnvelopes().size() - 1; i >= 0; i--) {
            var errors = transactions.getEnvelopes().get(i).getErrors();
            if (!errors.isEmpty()) {
                return errors.getLast().getResponse();
            }
        }
        return transactions.getErrors().isEmpty() ? "451 4.4.2 Delivery not confirmed"
                : transactions.getErrors().getLast().getResponse();
    }
}
