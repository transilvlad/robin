package com.mimecast.robin.storage;

import com.mimecast.robin.auth.SqlAuthManager;
import com.mimecast.robin.config.server.ServerConfig;
import com.mimecast.robin.queue.QueueFiles;
import com.mimecast.robin.queue.RelaySession;
import com.mimecast.robin.queue.bounce.BounceMessageGenerator;
import com.mimecast.robin.sasl.RecipientDirectory;
import com.mimecast.robin.sasl.SqlUserLookup;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.RefCountedFileMessageSource;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.session.EmailDirection;
import com.mimecast.robin.smtp.session.Session;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * Base class of the processors that deliver to local mailboxes.
 *
 * <p>Holds what they share so that every recipient is handled once: aliases are resolved for the mailbox
 * and for the relay alike, and mailboxes are delivered to from a session of their own, which leaves the
 * received envelope as it was for the relay and the bots.
 */
abstract class MailboxStorageProcessor extends AbstractStorageProcessor {
    private static final Logger log = LogManager.getLogger(MailboxStorageProcessor.class);

    /**
     * Delivery of a session to a mailbox backend.
     */
    @FunctionalInterface
    protected interface Delivery {

        /**
         * Delivers the only envelope of the session.
         *
         * @param local Session of the delivery.
         * @return Recipients that were not delivered to.
         * @throws IOException If nothing was delivered and the message is to be refused.
         */
        List<String> deliver(Session local) throws IOException;
    }

    /**
     * Resolves the recipients that are not bot addresses, which are all left to the relay.
     * <p>With recipient routing they were resolved when they were accepted, so only the local ones are returned.
     * The aliases are resolved once, by the first processor, or two backends would not deliver to the same mailboxes.
     *
     * @param envelope Received envelope.
     * @return Recipients, each once: an alias and its mailbox, or two aliases of one, are a single delivery.
     */
    protected List<String> resolveRecipients(MessageEnvelope envelope) {
        if (RecipientDirectory.isEnabled()) {
            return envelope.getResolvedRecipients().isEmpty() ? List.of() : envelope.getRoutedRecipients(true);
        }
        if (!envelope.hasResolvedRecipients()) {
            SqlUserLookup lookup = getUserLookup();
            envelope.setResolvedRecipients(distinct(envelope.getResolvedRecipients().stream()
                    .map(recipient -> resolveAlias(lookup, recipient)).toList(), MailboxStorageProcessor::foldDomain));
        }
        return envelope.getResolvedRecipients();
    }

    /**
     * Gets the mailboxes of recipients to deliver to, each once: their addresses differ in more than case.
     *
     * @param recipients Recipients.
     * @return Mailboxes, as first spelled.
     */
    protected static List<String> distinctMailboxes(List<String> recipients) {
        return distinct(recipients, SqlUserLookup::normalize);
    }

    /**
     * Folds the domain only: whether the case of a local part matters is up to the server of the address.
     */
    private static String foldDomain(String recipient) {
        int at = recipient.lastIndexOf('@') + 1;
        return recipient.substring(0, at) + recipient.substring(at).toLowerCase(Locale.ROOT);
    }

    private static List<String> distinct(List<String> recipients, UnaryOperator<String> key) {
        Map<String, String> distinct = new LinkedHashMap<>();
        recipients.forEach(recipient -> distinct.putIfAbsent(key.apply(recipient), recipient));
        return List.copyOf(distinct.values());
    }

    private static String resolveAlias(SqlUserLookup lookup, String recipient) {
        Optional<String> alias = lookup == null ? Optional.empty() : lookup.resolveAlias(recipient);
        alias.ifPresent(address -> log.debug("Resolved alias {} -> {}", recipient, address));
        return alias.orElse(recipient);
    }

    protected SqlUserLookup getUserLookup() {
        return SqlAuthManager.getUserLookup();
    }

    /**
     * Delivers to local mailboxes while the client waits.
     * <p>The delivery has a session and an envelope of its own: the received envelope keeps every
     * recipient, for the relay of the others, and its own reference on the message source.
     *
     * @param connection Connection instance.
     * @param recipients Mailboxes to deliver to.
     * @param config     Server configuration.
     * @param delivery   Delivery to the backend.
     * @throws IOException If a failed delivery cannot be queued.
     */
    protected void saveInline(Connection connection, List<String> recipients, ServerConfig config,
                              Delivery delivery) throws IOException {
        MessageEnvelope localEnvelope = connection.getSession().getEnvelopes().getLast().clone().setRcpts(recipients);
        Session local = new Session().setUID(connection.getSession().getUID())
                .setDirection(getDirection(connection))
                .addEnvelope(localEnvelope);
        try {
            for (String recipient : delivery.deliver(local)) {
                // Always recorded, or the notification would give the reason of an earlier failure.
                connection.getSession().getSessionTransactionList().addTransaction("LOCAL",
                        new RelaySession(local).getRejection(localEnvelope, recipient), true);
                processFailure(connection, config, recipient);
            }
        } finally {
            if (localEnvelope.getMessageSource() instanceof RefCountedFileMessageSource source) source.release();
        }
    }

    /**
     * Gets the direction of a delivery, which recipient routing only leaves to local mailboxes.
     */
    protected static EmailDirection getDirection(Connection connection) {
        return RecipientDirectory.isEnabled() ? EmailDirection.INBOUND : connection.getSession().getDirection();
    }

    /**
     * Queues a retry or a notification for a mailbox that was not delivered to.
     *
     * @param connection Connection instance.
     * @param config     Server configuration.
     * @param mailbox    The email address of the rejected mailbox.
     * @throws IOException If it cannot be queued.
     */
    protected abstract void processFailure(Connection connection, ServerConfig config, String mailbox) throws IOException;

    /**
     * Builds the notification to the sender of the message being received.
     *
     * @param connection Connection instance.
     * @param mailbox    The email address of the rejected mailbox.
     * @return Session to queue, its files persisted, or null when the message has no sender to notify.
     * @throws IOException If the notification cannot be persisted.
     */
    static RelaySession createBounce(Connection connection, String mailbox) throws IOException {
        return createBounce(connection, List.of(mailbox));
    }

    /**
     * Builds one notification to the sender of the message being received, for several recipients.
     *
     * @param connection Connection instance.
     * @param mailboxes  The email addresses not delivered to.
     * @return Session to queue, its files persisted, or null when the message has no sender to notify.
     * @throws IOException If the notification cannot be persisted.
     */
    static RelaySession createBounce(Connection connection, List<String> mailboxes) throws IOException {
        // Clone only to build the bounce; release its references afterwards.
        // clone() acquired a reference on each shared message source and this
        // clone is never Session.close()d, so clearEnvelopes() (which releases
        // reference-counted sources) balances the acquire and avoids a leak.
        Session bounceSource = connection.getSession().clone();
        try {
            // Earlier messages of the session may have the same recipient and another sender.
            RelaySession bounce = new BounceMessageGenerator(new RelaySession(bounceSource),
                    bounceSource.getEnvelopes().getLast(), mailboxes).toRelaySession();
            if (bounce == null) {
                log.info("Suppressing delivery status notification for null reverse path");
                return null;
            }
            if (!QueueFiles.persistEnvelopeFiles(bounce)) {
                QueueFiles.deletePersistedFiles(bounce);
                throw new IOException("Failed to persist delivery status notification");
            }
            return bounce;
        } finally {
            bounceSource.clearEnvelopes();
        }
    }
}
