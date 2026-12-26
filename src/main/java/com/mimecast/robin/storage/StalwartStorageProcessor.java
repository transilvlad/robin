package com.mimecast.robin.storage;

import com.mimecast.robin.config.StalwartConfig;
import com.mimecast.robin.config.server.ServerConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Factories;
import com.mimecast.robin.mime.EmailParser;
import com.mimecast.robin.queue.QueueFiles;
import com.mimecast.robin.queue.RelaySession;
import com.mimecast.robin.sasl.RecipientDirectory;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.connection.Connection;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Delivers inbound local mail directly into Stalwart using its native JMAP ingest path.
 */
public class StalwartStorageProcessor extends MailboxStorageProcessor {
    private static final Logger log = LogManager.getLogger(StalwartStorageProcessor.class);

    private final StalwartDirectDelivery directDelivery;

    public StalwartStorageProcessor() {
        this(new StalwartDirectDelivery());
    }

    StalwartStorageProcessor(StalwartDirectDelivery directDelivery) {
        this.directDelivery = directDelivery;
    }

    @Override
    protected boolean processInternal(Connection connection, EmailParser emailParser) throws IOException {
        ServerConfig serverConfig = Config.getServer();
        StalwartConfig stalwartConfig = serverConfig.getStalwart();
        if (!stalwartConfig.isEnabled()) {
            return true;
        }

        if (connection.getSession().getEnvelopes().isEmpty()) {
            log.warn("No envelopes present for Stalwart storage processing (session UID: {}). Skipping.", connection.getSession().getUID());
            return true;
        }

        MessageEnvelope envelope = connection.getSession().getEnvelopes().getLast();
        List<String> recipients = distinctMailboxes(resolveRecipients(envelope));
        if (connection.getSession().isOutbound() && !RecipientDirectory.isEnabled()) {
            // Without routing the relay takes every recipient, the local ones through the MX of their own domain.
            log.debug("Skipping Stalwart direct ingest for outbound message uid={}", connection.getSession().getUID());
            return true;
        }
        if (recipients.isEmpty()) {
            log.debug("No local mailbox recipients, skipping Stalwart direct ingest.");
            return true;
        }

        if (!stalwartConfig.isInline()) {
            enqueueDelivery(connection, envelope, recipients);
            return true;
        }
        saveInline(connection, recipients, serverConfig, local -> {
            boolean success = directDelivery.deliver(local, 1, 0);
            var transactions = local.getSessionTransactionList().getEnvelopes();
            List<String> failed = transactions.isEmpty() ? recipients : transactions.getLast().getFailedRecipients();
            if (!success && failed.isEmpty()) {
                failed = recipients;
            }
            if (failed.isEmpty()) {
                log.info("Stalwart direct delivery successful for recipients={}", String.join(",", recipients));
            } else {
                log.warn("Stalwart direct delivery failed for recipients={} uid={}",
                        String.join(",", failed), connection.getSession().getUID());
            }
            return failed;
        });
        return true;
    }

    private void enqueueDelivery(Connection connection, MessageEnvelope envelope, List<String> recipients) throws IOException {
        RelaySession relaySession = new RelaySession(Factories.getSession()).setProtocol("stalwart-direct");
        relaySession.getSession().setDirection(connection.getSession().getDirection());

        MessageEnvelope queuedEnvelope = new MessageEnvelope()
                .setMail(envelope.getMail())
                .setRcpts(new ArrayList<>(recipients));
        queuedEnvelope.setFile(envelope.getFile());
        queuedEnvelope.setMessageSource(envelope.getMessageSource());

        relaySession.getSession().addEnvelope(queuedEnvelope);
        QueueFiles.enqueue(relaySession);

        log.info("Queued Stalwart direct delivery for sender={} recipients={} uid={}",
                envelope.getMail(), String.join(",", recipients), connection.getSession().getUID());
    }

    @Override
    protected void processFailure(Connection connection, ServerConfig config, String mailbox) throws IOException {
        MessageEnvelope envelope = connection.getSession().getEnvelopes().getLast();
        if (!config.getStalwart().getFailureBehaviour().equalsIgnoreCase("bounce")) {
            enqueueDelivery(connection, envelope, List.of(mailbox));
            return;
        }
        RelaySession bounce = createBounce(connection, mailbox);
        if (bounce != null) {
            log.info("Bouncing rejected Stalwart mailbox='{}' sender='{}' uid={}", mailbox, envelope.getMail(), connection.getSession().getUID());
            QueueFiles.enqueue(bounce);
        }
    }
}
