package com.mimecast.robin.storage;

import com.mimecast.robin.config.server.ServerConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Factories;
import com.mimecast.robin.sasl.SqlUserLookup;
import com.mimecast.robin.sasl.RecipientDirectory;
import com.mimecast.robin.mime.EmailParser;
import com.mimecast.robin.mime.headers.ChaosHeaders;
import com.mimecast.robin.mime.headers.MimeHeader;
import com.mimecast.robin.queue.QueueFiles;
import com.mimecast.robin.queue.RelaySession;
import com.mimecast.robin.queue.relay.DovecotLdaClient;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.transaction.EnvelopeTransactionList;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * DovecotStorageProcessor delivers emails to user mailboxes using either LDA or LMTP backends.
 * <p>
 * Backend selection is static and configured via dovecot.json5:
 * <ul>
 *   <li>LDA (Local Delivery Agent): Requires Robin and Dovecot in the same container, uses UNIX socket and binary.</li>
 *   <li>LMTP (Local Mail Transfer Protocol): Default, uses a configurable LMTP server list, works with SQL auth and does not require Robin and Dovecot in the same container.</li>
 * </ul>
 * Backend-specific options are grouped under saveLda and saveLmtp config objects. Shared options are top-level.
 * <p>
 * This processor filters out bot addresses, handles delivery failures, and supports chaos headers for testing.
 * <p>
 * LMTP deliveries use a connection pool to limit concurrent connections and prevent overwhelming Dovecot.
 */
public class DovecotStorageProcessor extends MailboxStorageProcessor {
    private static final Logger log = LogManager.getLogger(DovecotStorageProcessor.class);
    private final PooledLmtpDelivery pooledLmtpDelivery;

    public DovecotStorageProcessor() {
        this(new PooledLmtpDelivery());
    }

    DovecotStorageProcessor(PooledLmtpDelivery pooledLmtpDelivery) {
        this.pooledLmtpDelivery = pooledLmtpDelivery;
    }

    /**
     * Processes the email for mailbox storage using the configured backend.
     * <p>
     * Selects LDA or LMTP backend based on which is enabled in dovecot.json5. LMTP takes precedence if both are enabled.
     * Filters out bot addresses and logs all major actions.
     *
     * @param connection  Connection instance.
     * @param emailParser EmailParser instance.
     * @return True if the email is not spam, false if spam is detected.
     * @throws IOException If an I/O error occurs during processing.
     */
    @Override
    protected boolean processInternal(Connection connection, EmailParser emailParser) throws IOException {
        ServerConfig config = Config.getServer();

        if (connection.getSession().getEnvelopes().isEmpty()) {
            log.warn("No envelopes present for Dovecot storage processing (session UID: {}). Skipping.", connection.getSession().getUID());
            return true;
        }

        // Determine backend by checking which one is enabled. LMTP takes precedence if both are enabled.
        if (config.getDovecot().getSaveLmtp().isEnabled()) {
            saveToLmtp(connection, emailParser, config);
        } else if (config.getDovecot().getSaveLda().isEnabled()) {
            saveToLda(connection, emailParser, config);
        } else {
            log.debug("No mailbox delivery backend enabled. Skipping mailbox delivery.");
        }

        log.debug("Completed Dovecot storage processing for uid={}", connection.getSession().getUID());
        return true;
    }

    /**
     * Save email to LMTP backend.
     * <p>
     * Only enabled if saveLmtp.enabled is true. LMTP is the default backend and recommended for distributed setups.
     * Uses a configurable LMTP server list and supports SQL authentication.
     * Implements inline delivery with retry logic matching LDA behavior.
     * Filters out bot addresses and logs delivery actions.
     * <p>
     * Uses a connection pool for efficient connection reuse - TCP connections and LHLO handshakes
     * are reused across deliveries, significantly improving throughput.
     *
     * @param connection  Connection instance.
     * @param emailParser EmailParser instance.
     * @param config      Server configuration.
     * @throws IOException If an I/O error occurs during processing.
     */
    protected void saveToLmtp(Connection connection, EmailParser emailParser, ServerConfig config) throws IOException {
        MessageEnvelope envelope = connection.getSession().getEnvelopes().getLast();
        List<String> mailboxes = selectMailboxRecipients(envelope, config, connection.getSession().isOutbound());
        if (mailboxes.isEmpty()) {
            log.debug("No local mailbox recipients, skipping LMTP processing.");
            return;
        }

        // Chaos testing: fail named recipients before LMTP and send them through the failure behaviour.
        List<String> chaosFailed = getChaosFailedRecipients(emailParser, mailboxes);
        if (!chaosFailed.isEmpty()) {
            mailboxes = new ArrayList<>(mailboxes);
            mailboxes.removeAll(chaosFailed);
            for (String recipient : chaosFailed) {
                log.info("Chaos header failing LMTP delivery for recipient={} uid={}", recipient, connection.getSession().getUID());
                connection.getSession().getSessionTransactionList().addTransaction("LOCAL",
                        "451 4.4.2 Delivery failed by chaos header", true);
                processFailure(connection, config, recipient);
            }
            if (mailboxes.isEmpty()) {
                return;
            }
        }

        log.info("Invoking LMTP delivery for sender={} recipients={} outbound={}",
                envelope.getMail(),
                String.join(",", mailboxes),
                connection.getSession().isOutbound());

        if (!config.getDovecot().getSaveLmtp().isInline()) {
            enqueueLmtpDelivery(connection, envelope, mailboxes, config);
            return;
        }
        saveInline(connection, mailboxes, config, local -> {
            if (pooledLmtpDelivery.deliver(local, config.getDovecot().getInlineSaveMaxAttempts(),
                    Math.toIntExact(config.getDovecot().getInlineSaveRetryDelay()))) {
                log.info("LMTP delivery successful after pooled delivery");
            }
            var transactions = local.getSessionTransactionList().getEnvelopes();
            return transactions.isEmpty() ? local.getEnvelopes().getLast().getRcpts()
                    : transactions.getLast().getUndeliveredLmtpRecipients(local.getEnvelopes().getLast().getRcpts());
        });
    }

    /**
     * Gets recipients whose LMTP delivery a chaos header forces to fail.
     *
     * @param emailParser EmailParser instance or null.
     * @param recipients  Recipients about to be delivered.
     * @return Recipients to fail, in delivery order.
     */
    private static List<String> getChaosFailedRecipients(EmailParser emailParser, List<String> recipients) {
        if (!Config.getServer().isChaosHeaders() || emailParser == null) {
            return List.of();
        }

        List<String> failed = new ArrayList<>();
        for (MimeHeader header : new ChaosHeaders(emailParser).getByValue(ChaosHeaders.TARGET_DOVECOT_LMTP)) {
            String recipient = header.getParameter("recipient");
            if (recipient == null) {
                log.warn("Ignoring {} chaos header without recipient parameter", ChaosHeaders.TARGET_DOVECOT_LMTP);
                continue;
            }
            recipients.stream()
                    .filter(r -> r.equalsIgnoreCase(recipient) && !failed.contains(r))
                    .forEach(failed::add);
        }
        return failed;
    }

    private void enqueueLmtpDelivery(Connection connection, MessageEnvelope envelope,
                                     List<String> recipients, ServerConfig config) throws IOException {
        RelaySession relaySession = new RelaySession(Factories.getSession())
                .setProtocol("lmtp");

        var lmtpConfig = config.getDovecot().getSaveLmtp();
        relaySession.getSession()
                .setDirection(getDirection(connection))
                .setMx(lmtpConfig.getServers())
                .setPort(lmtpConfig.getPort())
                .setTls(lmtpConfig.isTls())
                .setLhlo(Config.getServer().getHostname());

        MessageEnvelope queuedEnvelope = new MessageEnvelope()
                .setMail(envelope.getMail())
                .setRcpts(new ArrayList<>(recipients));
        queuedEnvelope.setFile(envelope.getFile());
        queuedEnvelope.setMessageSource(envelope.getMessageSource());

        relaySession.getSession().addEnvelope(queuedEnvelope);
        QueueFiles.enqueue(relaySession);

        log.info("Queued LMTP delivery for sender={} recipients={} uid={}",
                envelope.getMail(),
                String.join(",", recipients),
                connection.getSession().getUID());
    }

    private void enqueueLdaDelivery(Connection connection, MessageEnvelope envelope,
                                    List<String> recipients, String folder) throws IOException {
        RelaySession relaySession = new RelaySession(Factories.getSession())
                .setProtocol("dovecot-lda")
                .setMailbox(folder);

        relaySession.getSession().setDirection(getDirection(connection));

        MessageEnvelope queuedEnvelope = new MessageEnvelope()
                .setMail(envelope.getMail())
                .setRcpts(new ArrayList<>(recipients));
        queuedEnvelope.setFile(envelope.getFile());
        queuedEnvelope.setMessageSource(envelope.getMessageSource());

        relaySession.getSession().addEnvelope(queuedEnvelope);
        QueueFiles.enqueue(relaySession);

        log.info("Queued Dovecot LDA delivery for sender={} recipients={} folder={} uid={}",
                envelope.getMail(),
                String.join(",", recipients),
                folder,
                connection.getSession().getUID());
    }

    /**
     * Save email to LDA backend.
     * <p>
     * Only enabled if saveLda.enabled is true. Requires Robin and Dovecot in the same container.
     * Filters out bot addresses and handles delivery failures and bounces.
     *
     * @param connection  Connection instance.
     * @param emailParser EmailParser instance.
     * @param config      Server configuration.
     * @throws IOException If an I/O error occurs during processing.
     */
    protected void saveToLda(Connection connection, EmailParser emailParser, ServerConfig config) throws IOException {
        // Get current envelope and log info.
        MessageEnvelope envelope = connection.getSession().getEnvelopes().getLast();

        // Resolve aliases before delivery so emails go to the correct mailbox.
        List<String> mailboxes = distinctMailboxes(resolveRecipients(envelope));
        if (mailboxes.isEmpty()) {
            log.debug("No mailbox recipients, skipping Dovecot LDA processing.");
            return;
        }

        String folder = getLdaFolder(connection, config);
        log.info("Invoking Dovecot LDA for sender={} recipients={} outbound={} folder={}",
                envelope.getMail(),
                String.join(",", mailboxes),
                connection.getSession().isOutbound(),
                folder);

        if (!config.getDovecot().getSaveLda().isInline()) {
            enqueueLdaDelivery(connection, envelope, mailboxes, folder);
            return;
        }
        saveInline(connection, mailboxes, config, local -> {
            DovecotLdaClient client = new DovecotLdaClient(new RelaySession(local).setMailbox(folder));
            if (config.isChaosHeaders() && emailParser != null) {
                client.setChaosHeaders(new ChaosHeaders(emailParser));
            }
            client.send();

            EnvelopeTransactionList transactions = local.getSessionTransactionList().getEnvelopes().getLast();
            // A submitted message has a single delivery, to the sender's own mailbox.
            boolean failed = local.isInbound()
                    ? transactions.getFailedRecipients().size() == local.getEnvelopes().getLast().getRcpts().size()
                    : transactions.getMail().isError();
            if (failed && !RecipientDirectory.isEnabled()) {
                log.error("Dovecot LDA complete delivery failure");
                throw new IOException("Storage unable to save to Dovecot LDA");
            }
            return transactions.getFailedRecipients();
        });
    }

    private static String getLdaFolder(Connection connection, ServerConfig config) {
        return RecipientDirectory.isEnabled() || connection.getSession().isInbound()
                ? config.getDovecot().getSaveLda().getInboxFolder()
                : config.getDovecot().getSaveLda().getSentFolder();
    }

    /**
     * Selects the mailboxes to deliver to, and leaves the other recipients to the outbound relay.
     * <p>
     * Outbound messages may carry external recipients which the mailbox server does not host.
     * Delivering those over LMTP only produces rejections and retries, and mailbox servers that
     * create mailboxes on delivery would create them for external addresses. A recipient the lookup
     * finds is not relayed either, or it would get a second copy through the MX of its own domain.
     * Without a lookup nothing tells the two apart, so every recipient is delivered to and relayed.
     *
     * @param envelope Received envelope.
     * @param config   Server configuration.
     * @param outbound True when the relay takes the recipients that are not mailboxes.
     * @return Mailboxes, each once.
     * @throws IOException If the lookup fails and the relay would get the recipients delivered to anyway.
     */
    private List<String> selectMailboxRecipients(MessageEnvelope envelope, ServerConfig config,
                                                 boolean outbound) throws IOException {
        List<String> resolved = resolveRecipients(envelope);
        SqlUserLookup lookup = getUserLookup();
        if (RecipientDirectory.isEnabled() || lookup == null || !config.getDovecot().isUserLookup()) {
            return distinctMailboxes(resolved);
        }
        if (!outbound) {
            return distinctMailboxes(filterLocalRecipients(resolved, recipient -> lookup.lookup(recipient).isPresent()));
        }

        List<String> mailboxes = new ArrayList<>();
        try {
            for (String recipient : resolved) {
                if (lookup.lookup(recipient).isPresent()) {
                    mailboxes.add(recipient);
                }
            }
        } catch (RuntimeException e) {
            throw new IOException("Local user lookup failed for a submitted message: " + e.getMessage(), e);
        }
        envelope.setRelayRecipients(resolved.stream().filter(recipient -> !mailboxes.contains(recipient)).toList());
        return distinctMailboxes(mailboxes);
    }

    /**
     * Filters recipients with the given local user predicate.
     * <p>
     * A recipient is kept if the predicate fails so lookup outages do not drop mail.
     *
     * @param recipients  Recipient addresses.
     * @param isLocalUser Predicate returning true for local mailbox users.
     * @return Recipients that are local mailbox users.
     */
    static List<String> filterLocalRecipients(List<String> recipients, Predicate<String> isLocalUser) {
        List<String> local = new ArrayList<>();
        for (String recipient : recipients) {
            boolean keep;
            try {
                keep = isLocalUser.test(recipient);
            } catch (RuntimeException e) {
                log.warn("Local user lookup failed for {}, delivering anyway: {}", recipient, e.getMessage());
                keep = true;
            }
            if (keep) {
                local.add(recipient);
            } else {
                log.debug("Skipping LMTP storage for non-local recipient: {}", recipient);
            }
        }
        return local;
    }

    /**
     * Process delivery failure for a mailbox.
     * <p>
     * Handles bounce or retry logic based on dovecot.json5 'failureBehaviour'.
     * Determines the protocol to queue for retry based on the enabled backend.
     *
     * @param connection Connection instance.
     * @param config     Server configuration.
     * @param mailbox    The email address of the rejected mailbox.
     */
    @Override
    protected void processFailure(Connection connection, ServerConfig config, String mailbox) throws IOException {
        MessageEnvelope envelope = connection.getSession().getEnvelopes().getLast();
        var dovecotConfig = config.getDovecot();

        // Queue bounce email.
        if (dovecotConfig.getFailureBehaviour().equalsIgnoreCase("bounce")) {
            RelaySession bounce = createBounce(connection, mailbox);
            if (bounce != null) {
                log.info("Bouncing rejected mailbox='{}' sender='{}' uid={}", mailbox, envelope.getMail(), connection.getSession().getUID());
                QueueFiles.enqueue(bounce);
            }
            return;
        }

        // Queue retry delivery with the enabled backend: LMTP takes precedence.
        log.info("Enqueuing failed mailbox='{}' for action={} uid={}", mailbox, dovecotConfig.getFailureBehaviour(), connection.getSession().getUID());
        if (dovecotConfig.getSaveLmtp().isEnabled()) {
            enqueueLmtpDelivery(connection, envelope, List.of(mailbox), config);
        } else {
            enqueueLdaDelivery(connection, envelope, List.of(mailbox), getLdaFolder(connection, config));
        }
    }
}
