package com.mimecast.robin.storage;

import com.mimecast.robin.config.S3Config;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Factories;
import com.mimecast.robin.mime.EmailParser;
import com.mimecast.robin.queue.QueueFiles;
import com.mimecast.robin.queue.RelaySession;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.session.Session;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.util.ArrayList;

/**
 * Stores a copy of each received message in an S3 compatible store, as set in s3.json5.
 * <p>In mode {@code sync} the message is stored while the client waits, and one that could not be stored
 * is queued for another attempt or bounced, as {@code failureBehaviour} says. In mode {@code async} it is
 * queued at once and stored from the relay queue, which retries it up to {@code maxRetryCount} times.
 * <p>A store that is down never refuses mail. A message that cannot be queued is refused for the sender to
 * retry, as the other processors do, so that no copy is lost without a trace.
 */
public class S3StorageProcessor extends AbstractStorageProcessor {
    private static final Logger log = LogManager.getLogger(S3StorageProcessor.class);

    /**
     * Protocol of relay queue items that store a message in S3.
     */
    public static final String PROTOCOL = "s3";

    private final S3Delivery delivery;

    public S3StorageProcessor() {
        this(new S3Delivery());
    }

    S3StorageProcessor(S3Delivery delivery) {
        this.delivery = delivery;
    }

    @Override
    protected boolean processInternal(Connection connection, EmailParser emailParser) throws IOException {
        S3Config config = Config.getServer().getS3();
        if (!config.isEnabled()) {
            return true;
        }
        Session session = connection.getSession();
        if (session.getEnvelopes().isEmpty()) {
            log.warn("No envelopes present for S3 storage processing (session UID: {}). Skipping.", session.getUID());
            return true;
        }
        if (session.isOutbound() ? !config.isOutbound() : !config.isInbound()) {
            log.debug("S3 storage is off for this direction, skipping uid={}", session.getUID());
            return true;
        }

        MessageEnvelope envelope = session.getEnvelopes().getLast();
        String key = S3Delivery.key(config, session, session.getEnvelopes().size());
        if (!config.isSync()) {
            enqueue(connection, envelope, key);
            return true;
        }

        Exception failure = null;
        int attempts = config.getInlineSaveMaxAttempts();
        for (int attempt = 1; attempt <= attempts; attempt++) {
            try {
                delivery.store(envelope, key, session.getDirection());
                return true;
            } catch (IOException | RuntimeException e) {
                // A setting the request cannot be built from fails like a store that is down.
                failure = e;
                log.warn("S3 storage attempt {} of {} failed for key={} uid={}: {}",
                        attempt, attempts, key, session.getUID(), e.getMessage());
            }
            if (attempt < attempts && !sleep(config.getInlineSaveRetryDelay())) {
                break;
            }
        }
        processFailure(connection, config, envelope, key, failure);
        return true;
    }

    /**
     * Queues another attempt or a notification for a message that could not be stored while the client waited.
     */
    private void processFailure(Connection connection, S3Config config, MessageEnvelope envelope, String key,
                                Exception failure) throws IOException {
        if (!"bounce".equals(config.getFailureBehaviour())) {
            enqueue(connection, envelope, key);
            return;
        }
        // The notification gives this as the reason.
        connection.getSession().getSessionTransactionList().addTransaction("LOCAL",
                "451 4.3.0 S3 storage failed: " + (failure == null ? "interrupted" : failure.getMessage()), true);
        RelaySession bounce = MailboxStorageProcessor.createBounce(connection, new ArrayList<>(envelope.getRcpts()));
        if (bounce != null) {
            log.info("Bouncing message not stored in S3: sender='{}' uid={}", envelope.getMail(), connection.getSession().getUID());
            QueueFiles.enqueue(bounce);
        }
    }

    private void enqueue(Connection connection, MessageEnvelope envelope, String key) throws IOException {
        RelaySession relaySession = new RelaySession(Factories.getSession()).setProtocol(PROTOCOL).setMailbox(key);
        relaySession.getSession().setDirection(connection.getSession().getDirection());

        MessageEnvelope queuedEnvelope = new MessageEnvelope()
                .setMail(envelope.getMail())
                .setRcpts(new ArrayList<>(envelope.getRcpts()));
        queuedEnvelope.setFile(envelope.getFile());
        queuedEnvelope.setMessageSource(envelope.getMessageSource());
        relaySession.getSession().addEnvelope(queuedEnvelope);

        QueueFiles.enqueue(relaySession);
        log.info("Queued S3 storage for sender={} recipients={} key={} uid={}", envelope.getMail(),
                envelope.getRcpts().size(), key, connection.getSession().getUID());
    }

    /**
     * Waits between attempts.
     *
     * @return False if interrupted, which ends the attempts.
     */
    boolean sleep(int seconds) {
        try {
            Thread.sleep(seconds * 1000L);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
