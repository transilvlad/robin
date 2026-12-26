package com.mimecast.robin.queue.relay;

import com.mimecast.robin.config.BasicConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Factories;
import com.mimecast.robin.mime.EmailParser;
import com.mimecast.robin.mime.headers.ChaosHeaders;
import com.mimecast.robin.mime.headers.MimeHeader;
import com.mimecast.robin.mx.SessionRouting;
import com.mimecast.robin.queue.QueueFiles;
import com.mimecast.robin.queue.RelaySession;
import com.mimecast.robin.signing.DkimSigningHelper;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.RefCountedFileMessageSource;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.session.Session;
import com.mimecast.robin.sasl.RecipientDirectory;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * Relay message.
 */
public class RelayMessage {
    private static final Logger log = LogManager.getLogger(RelayMessage.class);

    private final Connection connection;
    private final EmailParser parser;
    protected BasicConfig relayConfig = Config.getServer().getRelay();

    /**
     * Constructs a RelayMessage with the given connection and optional parser.
     *
     * @param connection Connection instance.
     */
    public RelayMessage(Connection connection) {
        this(connection, null);
    }

    /**
     * Constructs a RelayMessage with the given connection and parser.
     *
     * @param connection Connection instance.
     * @param parser     EmailParser instance.
     */
    public RelayMessage(Connection connection, EmailParser parser) {
        this.connection = connection;
        this.parser = parser;
    }

    /**
     * Sets the relay configuration.
     *
     * @param relayConfig Relay configuration.
     * @return RelayMessage instance.
     */
    public RelayMessage setRelayConfig(BasicConfig relayConfig) {
        this.relayConfig = relayConfig;
        return this;
    }

    /**
     * Relay the message based on the connection and parser.
     *
     * <p>Either every relay session is queued or none is: they are queued in one write, so a
     * message the queue does not take can be refused with a temporary failure.
     *
     * @return List of Session instances created for relay.
     * @throws IOException Unable to queue the relay sessions.
     */
    public List<Session> relay() throws IOException {
        // Sessions for relay.
        final List<Session> sessions = new ArrayList<>();
        final List<Session> mxSessions = new ArrayList<>();

        // Bot addresses have no mailbox at a relay host, and aliases resolved here may be unknown there.
        boolean hasRecipients = !connection.getSession().getEnvelopes().getLast().getResolvedRecipients().isEmpty();

        // Check if parser given and relay header if not disabled.
        if (parser != null && hasRecipients) {
            Optional<MimeHeader> optional = parser.getHeaders().get("x-robin-relay");
            if (!relayConfig.getBooleanProperty("disableRelayHeader")) {
                optional.ifPresent(header -> sessions.add(getRelaySession(header, connection.getSession().getEnvelopes().getLast())));
            }
        }

        // Inbound relay if enabled. Gated by its own inboundEnabled flag, NOT the
        // master "enabled" switch (which only controls whether the relay queue
        // workers run and must stay true wherever bot replies are
        // queued). Reusing "enabled" here relayed every inbound message to the
        // configured host and, worse, cloned its envelope without ever releasing
        // the reference, leaking the spool file on every message.
        if (connection.getSession().isInbound() && hasRecipients && relayConfig.getBooleanProperty("inboundEnabled")) {
            sessions.add(getRelaySession(relayConfig, connection.getSession().getEnvelopes().getLast()));
        }

        boolean managedRouting = RecipientDirectory.isEnabled();
        // Managed inbound aliases can forward only final, explicitly authorized external targets.
        if ((connection.getSession().isOutbound() || managedRouting)
                && relayConfig.getBooleanProperty("outboundEnabled")) {
            // Outbound MX relay if enabled.
            if (relayConfig.getBooleanProperty("outboundMxEnabled")) {
                // Persist all recipient domains before DNS can fail.
                MessageEnvelope currentEnvelope = connection.getSession().getEnvelopes().getLast().clone();
                currentEnvelope.setRcpts(managedRouting
                        ? currentEnvelope.getRoutedRecipients(false) : currentEnvelope.getRelayRecipients());
                Session current = new Session().setDirection(connection.getSession().getDirection())
                        .addEnvelope(currentEnvelope);
                try {
                    if (!currentEnvelope.getRcpts().isEmpty()) {
                        mxSessions.addAll(new SessionRouting(current).getDeferredSessions());
                    }
                } finally {
                    current.clearEnvelopes();
                }
                sessions.addAll(mxSessions);
            }
        }

        // Enqueue sessions if any.
        if (!sessions.isEmpty()) {
            log.info("Relaying session: {}", sessions.size());

            // Capture reference-counted sources before persist repoints the
            // envelope files to the queue. Every relay envelope is a clone that
            // acquired a reference on the shared source; release it after enqueue
            // so the spool file is not leaked.
            List<List<RefCountedFileMessageSource>> acquired = new ArrayList<>();
            for (Session session : sessions) {
                List<RefCountedFileMessageSource> sources = new ArrayList<>();
                for (MessageEnvelope env : session.getEnvelopes()) {
                    if (env != null && env.getMessageSource() instanceof RefCountedFileMessageSource rc) {
                        sources.add(rc);
                    }
                }
                acquired.add(sources);
            }

            ChaosHeaders chaosHeaders = Config.getServer().isChaosHeaders() && parser != null ? new ChaosHeaders(parser) : null;

            // Relay sessions whose files are persisted, queued together once all are ready.
            List<RelaySession> relaySessions = new ArrayList<>();
            boolean handedToQueue = false;
            try {
                for (Session session : sessions) {
                    // Wrap into a relay session. Folder selection is protocol-specific.
                    RelaySession relaySession = new RelaySession(session)
                            .setProtocol(mxSessions.contains(session) ? "mx" : "esmtp");

                    // Set mailbox folder only for LDA protocol (LMTP handles folder routing based on direction).
                    if ("dovecot-lda".equalsIgnoreCase(relaySession.getProtocol())) {
                        String folder = connection.getSession().isInbound()
                                ? Config.getServer().getDovecot().getSaveLda().getInboxFolder()
                                : Config.getServer().getDovecot().getSaveLda().getSentFolder();
                        relaySession.setMailbox(folder);
                    }

                    // Persist any envelope files to storage/queue before signing them.
                    relaySessions.add(relaySession);
                    if (!QueueFiles.persistEnvelopeFiles(relaySession)) {
                        throw new IOException("Failed to persist relay envelope files before enqueue");
                    }

                    // Apply DKIM signatures for outbound emails before delivery.
                    if (connection.getSession().isOutbound()) {
                        DkimSigningHelper.applyDkimSignaturesIfEnabled(relaySession, chaosHeaders);
                    }

                    // Apply IP pool selection if configured.
                    IpPoolSelector poolSelector = Factories.getIpPoolSelector();
                    String poolKey = poolSelector.selectPoolKey(relaySession.getSession());
                    relaySession.setPoolKey(poolKey);
                    String bindIp = poolSelector.selectAddress(poolKey);
                    if (bindIp != null) {
                        relaySession.getSession().setBind(bindIp);
                        log.debug("IP pool bind: session={} pool={} ip={}", relaySession.getUID(), poolKey, bindIp);
                    }
                }

                // Chaos testing: refuse as a queue that cannot be reached does; the files are cleaned up below.
                if (chaosHeaders != null && !chaosHeaders.getByValue(ChaosHeaders.TARGET_PERSISTENT_QUEUE).isEmpty()) {
                    log.info("Chaos header refusing to queue relay sessions: {}", relaySessions.size());
                    throw new IOException("Unable to enqueue item: refused by chaos header");
                }

                // Enqueue for relay delivery in one write, so the queue takes every relay session or none.
                handedToQueue = true;
                QueueFiles.enqueue(relaySessions);
            } catch (IOException | RuntimeException e) {
                // The queue cleans up the files of sessions it was handed; delete those persisted before.
                if (!handedToQueue) {
                    relaySessions.forEach(QueueFiles::deletePersistedFiles);
                }
                log.warn("Unable to queue relay for session={}: {}", connection.getSession().getUID(), e.getMessage());
                throw e instanceof IOException io ? io : new IOException("Unable to queue relay: " + e.getMessage(), e);
            } finally {
                // The message is queued or refused; release the references the envelope clones
                // acquired so the spool file can be freed.
                acquired.forEach(sources -> sources.forEach(RefCountedFileMessageSource::release));
            }

            for (RelaySession relaySession : relaySessions) {
                // Logged under the receiving session, so its log trail leads to the queued delivery.
                log.info("Queued relay: item={}, session={}, protocol={}", relaySession.getUID(),
                        relaySession.getSession().getUID(), relaySession.getProtocol());
            }
        }

        return sessions;
    }

    /**
     * Gets a new relay session from the relay header.
     *
     * @param header   Relay header.
     * @param envelope MessageEnvelope instance.
     * @return Session instance.
     */
    protected Session getRelaySession(MimeHeader header, MessageEnvelope envelope) {
        // Clone so every relay session owns its envelope copy, consistent with the
        // config/MX overloads. The clone's reference is released after enqueue.
        Session session = Factories.getSession()
                .addEnvelope(envelope.clone().setRcpts(envelope.getResolvedRecipients()));

        if (header.getValue().contains(":")) {
            String[] splits = header.getValue().split(":");
            session.setMx(Collections.singletonList(splits[0]));
            if (splits.length > 1) {
                session.setPort(Integer.parseInt(splits[1]));
            }
        } else {
            session.setMx(Collections.singletonList(header.getValue()));
        }

        log.info("Relay found for: {}:{}", session.getMx(), session.getPort());

        return session;
    }

    /**
     * Gets a new relay session from the relay header.
     *
     * @param relayConfig Relay configuration.
     * @return Session instance.
     */
    protected Session getRelaySession(BasicConfig relayConfig, MessageEnvelope envelope) {
        Session session = Factories.getSession()
                .setUID(connection.getSession().getUID())
                .setMx(Collections.singletonList(relayConfig.getStringProperty("host")))
                .setPort(Math.toIntExact(relayConfig.getLongProperty("port")))
                .setTlsRequired(relayConfig.getBooleanProperty("tls"))
                .addEnvelope(envelope.clone().setRcpts(envelope.getResolvedRecipients()));

        if (relayConfig.getStringProperty("protocol").equalsIgnoreCase("smtp")) {
            session.setHelo(Config.getServer().getHostname());
        } else if (relayConfig.getStringProperty("protocol").equalsIgnoreCase("lmtp")) {
            session.setLhlo(Config.getServer().getHostname());
        } else {
            session.setEhlo(Config.getServer().getHostname());
        }

        return session;
    }
}
