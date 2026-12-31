package com.mimecast.robin.queue;

import com.mimecast.robin.main.Config;
import com.mimecast.robin.smtp.session.Session;
import com.mimecast.robin.smtp.MessageEnvelope;

import java.io.Serial;
import java.io.Serializable;
import java.text.SimpleDateFormat;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Relay session.
 */
public class RelaySession implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * Unique identifier for this relay session.
     * This is final and cannot be changed, unlike the session UID which can be duplicated.
     */
    private final String uid;

    /**
     * Session.
     */
    private final Session session;

    /**
     * Protocol. (ESMTP as default)
     */
    private String protocol = "ESMTP";

    /**
     * Mailbox (Only for DOVECOT-LDA), or the object key for S3.
     */
    private String mailbox;

    /**
     * IP pool key assigned at enqueue time. Persists across retries.
     */
    private String poolKey;

    /**
     * Retry count.
     */
    private int retryCount = 0;

    /**
     * Maximum retry count for this session.
     */
    private int maxRetryCount;

    /**
     * Session creation time (epoch seconds).
     */
    private final long createTime;

    /**
     * Last retry bump time (epoch seconds).
     */
    private long lastRetryTime = 0;

    /**
     * Error delivery ended with, while delivery status notifications for its recipients are still
     * owed, or null while delivery goes on.
     */
    private String owedNotificationError;

    /**
     * Attempts made to prepare the owed notifications.
     */
    private int notificationAttempts = 0;

    /**
     * Why each recipient still owed a notification failed, as the replies that said so are not kept.
     */
    private List<OwedRecipient> owedRecipients = List.of();

    /**
     * Why a recipient owed a notification failed.
     *
     * @param envelope  Index of its envelope in the session.
     * @param recipient Recipient address.
     * @param reason    Reply its delivery failed with.
     */
    public record OwedRecipient(int envelope, String recipient, String reason) implements Serializable {}

    /**
     * Constructs a new RelaySession instance.
     */
    public RelaySession(Session session) {
        this(session, UUID.randomUUID().toString(), Instant.now().getEpochSecond());
    }

    private RelaySession(Session session, String uid, long createTime) {
        this.uid = uid;
        this.createTime = createTime;
        this.session = session;

        // Default to relay config value, or as many retries as the queue's retry schedule allows.
        this.maxRetryCount = Math.toIntExact(
            Config.getServer().getRelay().getLongProperty("maxRetryCount", (long) RetryScheduler.getTotalRetries())
        );
    }

    /**
     * Restores a relay session from persisted queue payload state.
     */
    public static RelaySession restore(Session session, String uid, String protocol, String mailbox, String poolKey,
                                       int retryCount, int maxRetryCount, long createTime, long lastRetryTime) {
        RelaySession relaySession = new RelaySession(session, uid, createTime);
        relaySession.protocol = protocol;
        relaySession.mailbox = mailbox;
        relaySession.poolKey = poolKey;
        relaySession.retryCount = retryCount;
        relaySession.maxRetryCount = maxRetryCount;
        relaySession.lastRetryTime = lastRetryTime;
        if (session != null) {
            // Earlier versions stored the queue retry count here, which made each delivery
            // attempt connect once for every earlier one.
            session.setRetry(0);
        }
        return relaySession;
    }

    /**
     * Gets the unique identifier for this relay session.
     *
     * @return String UID.
     */
    public String getUID() {
        return uid;
    }

    /**
     * Gets session.
     *
     * @return Session.
     */
    public Session getSession() {
        return session;
    }

    /**
     * Gets protocol.
     *
     * @return Protocol.
     */
    public String getProtocol() {
        return protocol;
    }

    /**
     * Gets maximum retry count for this session.
     *
     * @return Maximum retry count.
     */
    public int getMaxRetryCount() {
        return maxRetryCount;
    }

    /**
     * Sets protocol and updates maxRetryCount if DOVECOT-LDA, STALWART-DIRECT or S3.
     *
     * @param protocol Protocol.
     * @return Self.
     */
    public RelaySession setProtocol(String protocol) {
        this.protocol = protocol;

        if ("dovecot-lda".equalsIgnoreCase(protocol)) {
            this.maxRetryCount = Config.getServer().getDovecot().getMaxRetryCount(RetryScheduler.getTotalRetries());
        } else if ("stalwart-direct".equalsIgnoreCase(protocol)) {
            this.maxRetryCount = Config.getServer().getStalwart().getMaxRetryCount(RetryScheduler.getTotalRetries());
        } else if ("s3".equalsIgnoreCase(protocol)) {
            this.maxRetryCount = Config.getServer().getS3().getMaxRetryCount();
        }
        return this;
    }

    /**
     * Gets mailbox.
     *
     * @return Mailbox.
     */
    public String getMailbox() {
        return mailbox;
    }

    /**
     * Sets mailbox.
     *
     * @param mailbox Mailbox.
     * @return Self.
     */
    public RelaySession setMailbox(String mailbox) {
        this.mailbox = mailbox;
        return this;
    }

    /**
     * Gets IP pool key.
     *
     * @return Pool key string.
     */
    public String getPoolKey() {
        return poolKey;
    }

    /**
     * Sets IP pool key.
     *
     * @param poolKey Pool key string.
     * @return Self.
     */
    public RelaySession setPoolKey(String poolKey) {
        this.poolKey = poolKey;
        return this;
    }

    /**
     * Bumps retry count.
     *
     * @return Self.
     */
    public RelaySession bumpRetryCount() {
        this.retryCount++;
        this.lastRetryTime = Instant.now().getEpochSecond();
        return this;
    }

    /**
     * Gets create time in epoch seconds.
     *
     * @return Long.
     */
    public long getCreateTime() {
        return createTime;
    }

    /**
     * Gets the error delivery ended with, while notifications for the recipients left are owed.
     *
     * @return Error, or null while delivery goes on.
     */
    public String getOwedNotificationError() {
        return owedNotificationError;
    }

    /**
     * Gets the attempts made to prepare the owed notifications.
     *
     * @return Attempts.
     */
    public int getNotificationAttempts() {
        return notificationAttempts;
    }

    /**
     * Gets why each recipient still owed a notification failed.
     *
     * @return Recipients, by envelope index.
     */
    public List<OwedRecipient> getOwedRecipients() {
        return owedRecipients;
    }

    /**
     * Ends delivery with an error, leaving the recipients left to be notified, not delivered to.
     *
     * @param error      Error delivery ended with.
     * @param attempts   Attempts made to prepare their notifications.
     * @param recipients Why each of them failed, which {@link #getRejection(MessageEnvelope, String)} then gives.
     * @return Self.
     */
    public RelaySession owesNotifications(String error, int attempts, List<OwedRecipient> recipients) {
        this.owedNotificationError = error;
        this.notificationAttempts = attempts;
        this.owedRecipients = List.copyOf(recipients);
        return this;
    }

    /**
     * Records that no notification is owed any more, once all are prepared, so the item is
     * delivered, not notified again, if an administrator retries it.
     *
     * @return Self.
     */
    public RelaySession owesNoNotifications() {
        return owesNotifications(null, 0, List.of());
    }

    /**
     * Gets last retry time in epoch seconds.
     *
     * @return Long.
     */
    public long getLastRetryTime() {
        return lastRetryTime;
    }

    /**
     * Gets last retry date as formatted string.
     *
     * @return String.
     */
    public String getLastRetryDate() {
        // LastRetryTime is stored as epoch seconds; Date expects milliseconds.
        return new SimpleDateFormat("E, d MMM yyyy HH:mm:ss Z", Config.getProperties().getLocale())
                .format(new Date(lastRetryTime * 1000L));
    }

    /**
     * Gets retry count.
     *
     * @return Integer retry count.
     */
    public int getRetryCount() {
        return retryCount;
    }

    /**
     * Gets rejection.
     *
     * @return String.
     */
    public String getRejection() {
        var transactions = session.getSessionTransactionList();
        for (int i = transactions.getEnvelopes().size() - 1; i >= 0; i--) {
            var errors = transactions.getEnvelopes().get(i).getErrors();
            if (!errors.isEmpty()) {
                return errors.getLast().getResponse();
            }
        }
        var errors = transactions.getErrors();
        String response = errors.isEmpty() ? null : errors.getLast().getResponse();
        return response == null || response.isBlank() ? "451 4.4.2 Delivery not confirmed" : response;
    }

    /**
     * Returns the failure for this envelope/recipient, without borrowing another
     * message's diagnostic from the same SMTP session.
     */
    public String getRejection(MessageEnvelope envelope, String recipient) {
        var transactions = session.getSessionTransactionList();
        int index = session.getEnvelopes().indexOf(envelope);
        for (OwedRecipient owed : owedRecipients) {
            if (owed.envelope() == index && owed.recipient().equals(recipient)) {
                return owed.reason();
            }
        }
        if (index >= 0 && index < transactions.getEnvelopes().size()) {
            var envelopeTransactions = transactions.getEnvelopes().get(index);
            for (var finalReply : envelopeTransactions.getLmtp()) {
                if (finalReply.isError() && recipient.equals(finalReply.getAddress())) {
                    return finalReply.getResponse() == null || finalReply.getResponse().isBlank()
                            ? "451 4.4.2 Delivery not confirmed" : finalReply.getResponse();
                }
            }
            var recipientErrors = envelopeTransactions.getRcptErrors();
            for (int i = recipientErrors.size() - 1; i >= 0; i--) {
                var error = recipientErrors.get(i);
                if (recipient.equals(error.getAddress())) {
                    return error.getResponse() == null || error.getResponse().isBlank()
                            ? "451 4.4.2 Delivery not confirmed" : error.getResponse();
                }
            }
            var errors = envelopeTransactions.getErrors().stream()
                    .filter(error -> envelopeTransactions.getLmtp().isEmpty()
                            || !error.getCommand().equalsIgnoreCase("DATA") && !error.getCommand().equalsIgnoreCase("BDAT"))
                    .filter(error -> !error.getCommand().equalsIgnoreCase("RCPT")
                            && !error.getCommand().equalsIgnoreCase("LMTP")
                            || error.getAddress() == null).toList();
            if (!errors.isEmpty()) {
                String response = errors.getLast().getResponse();
                return response == null || response.isBlank() ? "451 4.4.2 Delivery not confirmed" : response;
            }
        }
        var errors = transactions.getErrors();
        String response = errors.isEmpty() ? null : errors.getLast().getResponse();
        return response == null || response.isBlank() ? "451 4.4.2 Delivery not confirmed" : response;
    }

    /**
     * Implements equality check by relay session UID.
     *
     * @return Boolean.
     */
    @Override
    public boolean equals(Object obj) {
        return obj instanceof RelaySession && Objects.equals(uid, ((RelaySession) obj).getUID());
    }

    /**
     * Generates hash code based on relay session UID.
     *
     * @return Hash code.
     */
    @Override
    public int hashCode() {
        return uid != null ? uid.hashCode() : 0;
    }
}
