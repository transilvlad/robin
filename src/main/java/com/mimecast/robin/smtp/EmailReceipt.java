package com.mimecast.robin.smtp;

import com.mimecast.robin.config.server.ListenerConfig;
import com.mimecast.robin.config.server.RblConfig;
import com.mimecast.robin.config.server.WebhookConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Extensions;
import com.mimecast.robin.main.Factories;
import com.mimecast.robin.scanners.rbl.RblChecker;
import com.mimecast.robin.scanners.rbl.RblResult;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.connection.SmtpProtocolException;
import com.mimecast.robin.smtp.extension.Extension;
import com.mimecast.robin.smtp.extension.server.ServerAuth;
import com.mimecast.robin.smtp.extension.server.ServerData;
import com.mimecast.robin.smtp.extension.server.ServerEhlo;
import com.mimecast.robin.smtp.extension.server.ServerMail;
import com.mimecast.robin.smtp.extension.server.ServerProcessor;
import com.mimecast.robin.smtp.extension.server.ServerRcpt;
import com.mimecast.robin.smtp.io.LineInputStream;
import com.mimecast.robin.smtp.metrics.SmtpMetrics;
import com.mimecast.robin.smtp.security.CommandRateCounter;
import com.mimecast.robin.smtp.security.ConnectionTracker;
import com.mimecast.robin.smtp.session.EmailDirection;
import com.mimecast.robin.smtp.session.Session;
import com.mimecast.robin.smtp.verb.BdatVerb;
import com.mimecast.robin.smtp.verb.Verb;
import com.mimecast.robin.smtp.webhook.WebhookResponse;
import com.mimecast.robin.util.Sleep;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.regex.Pattern;

/**
 * Email receipt runnable.
 *
 * <p>This is used to create threads for incoming connections.
 * <p>A new instance will be constructed for every socket connection the server receives.
 */
@SuppressWarnings("WeakerAccess")
public class EmailReceipt implements Runnable {
    private static final Logger log = LogManager.getLogger(EmailReceipt.class);

    /**
     * Single line reply a webhook may send instead of the command's own: a code, a space and text.
     */
    private static final Pattern WEBHOOK_REPLY = Pattern.compile("[245][0-5][0-9] [^\\p{Cc}\\p{Zl}\\p{Zp}]+");

    /**
     * Connection instance.
     */
    protected Connection connection;

    /**
     * Listener config instance.
     */
    private ListenerConfig config = new ListenerConfig();

    /**
     * Error limitation.
     * <p>Limits how many erroneous commands will be permitted.
     */
    private int errorLimit = 3;

    /**
     * Command rate counter for this connection.
     */
    private final CommandRateCounter commandRate = new CommandRateCounter();

    /**
     * Whitelist flag.
     * <p>When true, this connection bypasses RBL checks and command rate limiting.
     */
    private boolean whitelisted = false;

    /**
     * Counts the busy workers of the listener serving this receipt.
     */
    private IntSupplier activeWorkers = () -> 0;

    /**
     * Connection age deadline in epoch milliseconds, 0 for none.
     * <p>It starts when the connection is set up, so an implicit TLS handshake counts towards it.
     */
    private long sessionDeadline;

    /**
     * Constructs a new EmailReceipt instance with given Connection instance.
     * <p>For testing purposes only.
     *
     * @param connection Connection instance.
     */
    EmailReceipt(Connection connection) {
        this.connection = connection;
        connection.enableSmtpAudit(listenerName(
                connection.getSession().isSecurePort(),
                connection.getSession().isOutbound()));
    }

    /**
     * Constructs a new EmailReceipt instance with given Connection and listener configuration.
     * <p>For testing purposes only.
     *
     * @param connection Connection instance.
     * @param config     Listener configuration instance.
     */
    EmailReceipt(Connection connection, ListenerConfig config) {
        this(connection);
        this.config = config;
        this.errorLimit = config.getErrorLimit();
        this.sessionDeadline = config.getReadDeadline(config.getSessionTimeoutSeconds());
    }

    /**
     * Constructs a new EmailReceipt instance with given socket.
     *
     * @param socket      Inbound socket.
     * @param config      Listener configuration instance.
     * @param secure      Secure (TLS) listener.
     * @param submission  Submission (MSA) listener.
     * @param whitelisted True if the connecting IP is on the trusted whitelist.
     */
    public EmailReceipt(Socket socket, ListenerConfig config, boolean secure, boolean submission, boolean whitelisted) {
        this(socket, socket.getInetAddress(), config, secure, submission, whitelisted);
    }

    /**
     * Constructs a new EmailReceipt instance with given socket and client address.
     *
     * @param socket      Inbound socket.
     * @param client      Client address, which differs from the socket's peer behind a load balancer.
     * @param config      Listener configuration instance.
     * @param secure      Secure (TLS) listener.
     * @param submission  Submission (MSA) listener.
     * @param whitelisted True if the connecting IP is on the trusted whitelist.
     */
    public EmailReceipt(Socket socket, InetAddress client, ListenerConfig config, boolean secure, boolean submission,
                        boolean whitelisted) {
        this(socket, client, config, secure, submission);
        this.whitelisted = whitelisted;
    }

    /**
     * Constructs a new EmailReceipt instance with given socket.
     *
     * @param socket     Inbound socket.
     * @param config     Listener configuration instance.
     * @param secure     Secure (TLS) listener.
     * @param submission Submission (MSA) listener.
     */
    public EmailReceipt(Socket socket, ListenerConfig config, boolean secure, boolean submission) {
        this(socket, socket.getInetAddress(), config, secure, submission);
    }

    private EmailReceipt(Socket socket, InetAddress client, ListenerConfig config, boolean secure, boolean submission) {
        try {
            Session.clearLogContext(); // Pooled threads may carry an earlier connection's context.

            connection = new Connection(socket, client);
            // Keep this connection's UID on its log lines while helper sessions are created.
            Session.pinLogContext(connection.getSession());
            this.config = config;
            errorLimit = config.getErrorLimit();
            sessionDeadline = config.getReadDeadline(config.getSessionTimeoutSeconds());
            boolean authenticatedSubmission = submission || config.isAuthenticationRequired();
            connection.getSession().setDirection(authenticatedSubmission ? EmailDirection.OUTBOUND : EmailDirection.INBOUND);
            connection.enableSmtpAudit(listenerName(secure, authenticatedSubmission));

            // Enable TLS handling if secure listener.
            if (secure) {
                // The handshake is held to the time a command may take.
                connection.setReadDeadline(commandDeadline());
                connection.startTLS(false);
                connection.getSession().setStartTls(true);
                connection.buildStreams();
                connection.getSession().setTls(true);
                connection.getSession().setSecurePort(true);
            }

            log.debug("Created EmailReceipt for {}:{} (secure={}, submission={}) {}",
                    client.getHostAddress(),
                    socket.getPort(),
                    secure,
                    submission,
                    connection.getSession().getDirection().toString());
        } catch (IOException e) {
            log.info("Error initializing streams: {}", e.getMessage());
            // A failed implicit TLS handshake has closed the connection already; run() stops on it.
            if (connection != null) {
                connection.close();
            } else {
                try {
                    socket.close();
                } catch (IOException closeFailure) {
                    log.info("Socket already closed.");
                }
            }
        }
    }

    /**
     * Sets what counts the busy workers of the listener serving this receipt, which put it under
     * stress near the listener's maximumPoolSize.
     *
     * @param activeWorkers Counts the listener's busy workers.
     * @return Self.
     */
    public EmailReceipt setActiveWorkers(IntSupplier activeWorkers) {
        this.activeWorkers = activeWorkers;
        return this;
    }

    /**
     * Server receipt runner.
     * <p>The loop begins after a connection is received and the welcome message sent.
     * <p>It will stop is processing any command returns false.
     * <p>False can be returned is there was a problem processing said command or from QUIT.
     * <p>The loop will also break if the syntax error limit is reached.
     * <p>Once the loop breaks the connection is closed.
     */
    public void run() {
        // The connection could not be set up, so there is no session to run or record.
        if (connection == null) {
            return;
        }

        boolean transactionLimitReached = true;
        try {
            // Nobody is left to greet or look up after a setup failure such as a failed TLS handshake.
            if (connection.isClosed()) {
                connection.getSmtpAuditContext().setTerminationReason("setup_failure");
                return;
            }

            // Check client against RBLs and send appropriate greeting.
            // If blacklisted and inbound non-secure, send rejection.
            // Secure connections will perform RBL check at MAIL command.
            // Whitelisted IPs bypass this check entirely.
            if (connection.getSession().isInbound() &&
                    !connection.getSession().isSecurePort() &&
                    !whitelisted &&
                    !isReputableIp()) {
                // Send rejection message for blacklisted IP.
                connection.getSmtpAuditContext().setTerminationReason("rbl_rejection");
                connection.write(String.format(SmtpResponses.LISTED_CLIENT_550, connection.getSession().getUID()));
                return;
            } else {
                // Send normal welcome message for clean IPs.
                connection.write(String.format(SmtpResponses.GREETING_220, Config.getServer().getHostname(),
                        connection.getSession().getRdns(), connection.getSession().getDate()));
            }

            // Track successful connection.
            SmtpMetrics.incrementEmailReceiptStart();

            Verb verb;
            // While this node's connections or this listener's busy workers near their limit, each line
            // must arrive much sooner, so slow clients cannot hold them all (Postfix smtpd_timeout under stress).
            int stressConnections = whitelisted ? 0 : config.getStressConnections();
            int stressWorkers = whitelisted ? 0 : config.getStressWorkers();
            long stressTimeout = stressConnections > 0 || stressWorkers > 0
                    ? config.getStressCommandTimeoutSeconds() * 1000L : 0;
            BooleanSupplier stressed = () ->
                    stressConnections > 0 && ConnectionTracker.getNodeActiveConnections() >= stressConnections
                            || stressWorkers > 0 && activeWorkers.getAsInt() >= stressWorkers;
            for (int i = 0; i < config.getTransactionsLimit(); i++) {
                // A client trickling bytes resets the socket timeout on every read, so commands
                // and the whole session are bounded too.
                connection.setReadDeadline(commandDeadline());
                connection.setStressTimeout(stressTimeout, stressed);
                String read = connection.readCommand().trim();
                if (read.isEmpty()) {
                    log.debug("Read empty, breaking.");
                    transactionLimitReached = false;
                    break;
                }
                verb = new Verb(read);
                connection.getSmtpAuditContext().recordCommand();

                // Apply DoS protections before processing command.
                if (config.isDosProtectionEnabled()) {
                    if (!checkCommandRateLimits(stressed)) {
                        transactionLimitReached = false;
                        break; // Disconnect due to rate limit violation.
                    }
                }

                // Don't process if error.
                if (!isError(verb)) process(verb);

                // A refusal that left peer input unread closes the connection; nothing more may be read.
                if (connection.isRefused()) {
                    connection.getSmtpAuditContext().setTerminationReason("protocol_error");
                    transactionLimitReached = false;
                    break;
                }

                // Special handling for MAIL command on secure inbound connections.
                // Perform RBL check here once we know the connection is not outbound.
                // Secure port supports submission when authenticated.
                // Whitelisted IPs bypass this check entirely.
                if (verb.getVerb().equalsIgnoreCase("mail") &&
                        connection.getSession().isInbound() &&
                        connection.getSession().isSecurePort() &&
                        !whitelisted &&
                        !isReputableIp()) {
                    // Send rejection message for blacklisted IP.
                    connection.getSmtpAuditContext().setTerminationReason("rbl_rejection");
                    connection.write(String.format(SmtpResponses.LISTED_CLIENT_550, connection.getSession().getUID()));
                    transactionLimitReached = false;
                    break;
                }

                // Break the loop.
                // Break if error limit reached.
                if (verb.getCommand().equalsIgnoreCase("quit") || errorLimit <= 0) {
                    if (errorLimit <= 0) {
                        log.warn("Error limit reached.");
                        SmtpMetrics.incrementEmailReceiptLimit();
                        connection.getSmtpAuditContext().setTerminationReason("error_limit");
                    } else {
                        connection.getSmtpAuditContext().setTerminationReason("quit");
                    }
                    transactionLimitReached = false;
                    break;
                }
            }
            if (transactionLimitReached) {
                connection.getSmtpAuditContext().setTerminationReason("transaction_limit");
            }
        } catch (SmtpProtocolException e) {
            refuse(e);
        } catch (Exception e) {
            SmtpMetrics.incrementEmailReceiptException(e.getClass().getSimpleName());
            // A timeout talking to storage, a scanner or a proxy is not the client's.
            if (connection.isReadTimeout(e)) {
                if (e instanceof LineInputStream.StressTimeoutException) {
                    SmtpMetrics.incrementDosStressTimeout();
                }
                log.info("Timeout reading: {}", e.getMessage());
                connection.getSmtpAuditContext().setTerminationReason("timeout");
                reply(SmtpResponses.TIMEOUT_421);
            } else {
                connection.getSmtpAuditContext().setException(e);
                log.info("Error reading/writing: {}", e.getMessage());
            }
        } finally {
            com.mimecast.robin.smtp.security.SubmissionLimits.releaseConnection(connection);
            connection.getSmtpAuditContext().recordConnection(connection.getSession());
            connection.getSession().closeProxyConnections();

            if (Config.getServer().getStorage().getBooleanProperty("autoDelete", true)) {
                connection.getSession().close();
            }
            connection.close();
            Session.clearLogContext();
        }
    }

    /**
     * Replies to client input that cannot be framed safely; the connection is closed after.
     *
     * @param e SmtpProtocolException instance.
     */
    private void refuse(SmtpProtocolException e) {
        log.warn("Closing connection: {}", e.getMessage());
        connection.getSmtpAuditContext().setTerminationReason("protocol_error");
        try {
            connection.refuseAndClose(e.getResponse());
        } catch (IOException writeFailure) {
            // Already logged by the write.
        }
    }

    /**
     * Writes a last reply before the connection is closed; a failure to write is only logged.
     *
     * @param response SMTP reply string.
     */
    private void reply(String response) {
        try {
            connection.write(response);
        } catch (IOException writeFailure) {
            // Already logged by the write.
        }
    }

    /**
     * Gets the deadline of a command started now: the command timeout, or the session deadline if earlier.
     *
     * @return Deadline in epoch milliseconds, 0 for none.
     */
    private long commandDeadline() {
        long commandDeadline = config.getReadDeadline(config.getCommandTimeoutSeconds());
        return commandDeadline == 0 ? sessionDeadline
                : sessionDeadline == 0 ? commandDeadline : Math.min(commandDeadline, sessionDeadline);
    }

    private static String listenerName(boolean secure, boolean submission) {
        if (submission) {
            return secure ? "submissions" : "submission";
        }
        return secure ? "smtps" : "smtp";
    }

    /**
     * RBL lookup used by the receipt; replaceable in tests.
     */
    @FunctionalInterface
    interface RblLookup {
        List<RblResult> check(String ip, List<String> providers, int timeoutSeconds);
    }

    /**
     * Performs RBL check on client IP.
     *
     * @return false only if the client is listed and rejection is enabled.
     */
    private boolean isReputableIp() {
        return isReputableIp(Config.getServer().getRblConfig(), RblChecker::checkIpAgainstRbls);
    }

    /**
     * Performs RBL check on client IP and records the result in the session.
     * <p>A listed client is only refused when rejectEnabled is set; otherwise the
     * result is recorded for webhooks and later processing.
     *
     * @param rblConfig RBL configuration.
     * @param lookup    RBL lookup.
     * @return false only if the client is listed and rejection is enabled.
     */
    boolean isReputableIp(RblConfig rblConfig, RblLookup lookup) {
        String clientIp = connection.getSession().getFriendAddr();
        boolean isBlacklisted = false;
        String blacklistingRbl = null;

        // Only perform RBL check if enabled in configuration.
        if (rblConfig.isEnabled()) {
            log.debug("Checking IP {} against RBL lists", clientIp);

            List<String> rblProviders = rblConfig.getProviders();
            int timeoutSeconds = rblConfig.getTimeoutSeconds();

            // Check the client IP against configured RBL providers.
            List<RblResult> results = lookup.check(clientIp, rblProviders, timeoutSeconds);

            // Find the first RBL that lists this IP (if any).
            Optional<RblResult> blacklisted = results.stream()
                    .filter(RblResult::isListed)
                    .findFirst();

            if (blacklisted.isPresent()) {
                isBlacklisted = true;
                blacklistingRbl = blacklisted.get().getRblProvider();
                log.info("Client IP {} is blacklisted by {}", clientIp, blacklistingRbl);
            }
        }

        // Update session with RBL status and provider.
        connection.getSession()
                .setFriendInRbl(isBlacklisted)
                .setFriendRbl(blacklistingRbl);

        if (isBlacklisted && rblConfig.isRejectEnabled()) {
            // Track rejected connections due to RBL listing.
            SmtpMetrics.incrementEmailRblRejection();
            return false;
        }

        return true;
    }

    /**
     * Server extension processor.
     *
     * @param verb Verb instance.
     * @return Boolean.
     * @throws IOException Unable to communicate.
     */
    private boolean isError(Verb verb) throws IOException {
        if (verb.isError()) {
            connection.write(SmtpResponses.SYNTAX_ERROR_500);
            errorLimit--;
            return true;
        }

        return false;
    }

    /**
     * Server extension processor.
     *
     * @param verb Verb instance.
     * @throws IOException Unable to communicate.
     */
    private void process(Verb verb) throws IOException {
        // Check for XCLIENT extension separately due to security flag requirement.
        if ("XCLIENT".equalsIgnoreCase(verb.getKey())) {
            if (Config.getServer().isXclientEnabled()) {
                // XCLIENT is enabled, process as normal extension.
                processExtension(verb);
            } else {
                // XCLIENT is disabled, reject the command.
                handleUnrecognizedCommand();
            }
            return;
        }

        // Process all other extensions.
        if (Extensions.isExtension(verb)) {
            processExtension(verb);
        } else {
            handleUnrecognizedCommand();
        }
    }

    /**
     * Process an extension by calling webhook and then the server processor.
     *
     * @param verb Verb instance.
     * @throws IOException Unable to communicate.
     */
    private void processExtension(Verb verb) throws IOException {
        Optional<Extension> opt = Extensions.getExtension(verb);
        if (opt.isPresent()) {
            if (!checkSequence(verb)) {
                return;
            }

            // Call webhook before processing extension.
            if (!processWebhook(verb)) {
                // Webhook intercepted processing. A chunk it refused is not read, so the connection is
                // closed after its reply: the chunk's bytes must not be parsed as commands.
                if ("bdat".equalsIgnoreCase(verb.getKey())) {
                    connection.closeRefused();
                }
                countRefusedAuth(opt.get().getServer());
                return;
            }

            ServerProcessor server = opt.get().getServer();

            // Set limit if applicable.
            if (server instanceof ServerEhlo) {
                ((ServerEhlo) server).setEmailSizeLimit(config.getEmailSizeLimit());
            }
            if (server instanceof ServerMail) {
                ((ServerMail) server).setEnvelopeLimit(config.getEnvelopeLimit());
                ((ServerMail) server).setSkipFromValidation(config.isSkipFromValidation());
                ((ServerMail) server).setEmailSizeLimit(config.getEmailSizeLimit());
            }
            if (server instanceof ServerRcpt) {
                ((ServerRcpt) server).setRecipientsLimit(config.getRecipientsLimit());
            }
            if (server instanceof ServerData) {
                ((ServerData) server).setEmailSizeLimit(config.getEmailSizeLimit());
                ((ServerData) server).setListenerConfig(config);
            }

            boolean processed;
            try {
                processed = server.process(connection, verb);
            } finally {
                // One reply per command: the webhook's took the place of the command's own, or was not used.
                String unsent = connection.setSuccessReply(null);
                if (unsent != null) {
                    log.debug("Webhook reply not used, the command was not answered with one like it: {}", unsent);
                }
            }
            endTransaction(verb, processed);

            if (!processed) {
                countRefusedAuth(server);
            }
        }
    }

    /**
     * Counts a refused AUTH as an error, so password guessing is bounded per connection.
     * <p>Temporary refusals do not count. Refused RCPT does not either: a legitimate message to a
     * few departed users would lose its connection before DATA on every retry.
     *
     * @param server Processor of the command that was refused, by itself or by its webhook.
     */
    private void countRefusedAuth(ServerProcessor server) {
        if (server instanceof ServerAuth && connection.getLastSmtpStatus() >= 500) {
            errorLimit--;
        }
    }

    /**
     * Enforces the mail transaction order (RFC 5321 3.3, 4.1.4): MAIL only outside a transaction,
     * RCPT, DATA and BDAT only inside one. EHLO, HELO and LHLO abort an open transaction like RSET
     * does; STARTTLS does too, once it proceeds.
     *
     * @param verb Verb instance.
     * @return True to process the command, false when it was refused.
     * @throws IOException Unable to communicate.
     */
    private boolean checkSequence(Verb verb) throws IOException {
        String key = verb.getKey().toLowerCase();
        var envelopes = connection.getSession().getEnvelopes();
        MessageEnvelope last = envelopes.isEmpty() ? null : envelopes.getLast();
        boolean open = last != null && last.isTransactionOpen();
        switch (key) {
            case "ehlo", "helo", "lhlo" -> connection.reset();
            case "mail" -> {
                if (open) {
                    connection.write(String.format(SmtpResponses.NESTED_MAIL_503, connection.getSession().getUID()));
                    return false;
                }
                connection.reset(); // Drops the envelope a refused MAIL left behind.
            }
            case "rcpt", "data" -> {
                if (!open) {
                    connection.write(String.format(SmtpResponses.NEED_MAIL_503, connection.getSession().getUID()));
                    return false;
                }
            }
            default -> {
                // Other commands are valid anywhere. BDAT is checked by ServerData, which must read
                // and drop the chunk's bytes before refusing it, or they would be read as commands.
            }
        }
        return true;
    }

    /**
     * Ends the transaction once its message data has been handled: after DATA, after BDAT LAST,
     * and after a BDAT chunk that failed, since the message can no longer be completed.
     *
     * @param verb      Verb instance.
     * @param processed Whether the command succeeded.
     */
    private void endTransaction(Verb verb, boolean processed) {
        String key = verb.getKey().toLowerCase();
        boolean ends = key.equals("data")
                || key.equals("bdat") && (!processed || new BdatVerb(verb).isLast());
        var envelopes = connection.getSession().getEnvelopes();
        if (ends && !envelopes.isEmpty() && envelopes.getLast().isTransactionOpen()) {
            envelopes.getLast().endTransaction();
        }
    }

    /**
     * Handle unrecognized command by incrementing error counter and sending error response.
     *
     * @throws IOException Unable to communicate.
     */
    private void handleUnrecognizedCommand() throws IOException {
        errorLimit--;
        if (errorLimit == 0) {
            log.warn("Error limit reached.");
            return;
        }
        connection.write(SmtpResponses.UNRECOGNIZED_CMD_500);
    }

    /**
     * Process webhook for extension if configured.
     *
     * @param verb Verb instance.
     * @return True to continue processing, false to stop.
     * @throws IOException Unable to communicate.
     */
    private boolean processWebhook(Verb verb) throws IOException {
        try {
            Map<String, WebhookConfig> webhooks = Config.getServer().getWebhooks();
            String extensionKey = verb.getKey().toLowerCase();

            if (webhooks.containsKey(extensionKey)) {
                WebhookConfig config = webhooks.get(extensionKey);

                if (!config.isEnabled()) {
                    return true; // Continue processing.
                }

                log.debug("Calling webhook for extension: {}", extensionKey);
                WebhookResponse response = Factories.getWebhookCaller().call(config, connection, verb);

                // Check if webhook returned a custom SMTP response.
                String smtpResponse = Factories.getWebhookCaller().extractSmtpResponse(response.getBody());
                if (smtpResponse != null && !smtpResponse.isEmpty()) {
                    if (WEBHOOK_REPLY.matcher(smtpResponse).matches()) {
                        String reply = smtpResponse + " [" + connection.getSession().getUID() + "]";
                        if (!smtpResponse.startsWith("2")) {
                            connection.write(reply);
                            return false; // Stop processing, webhook provided response.
                        }
                        // The command is still processed and may be refused, so its success reply is the one replaced.
                        connection.setSuccessReply(reply);
                        return true;
                    }
                    log.warn("Webhook SMTP response ignored, not a single line 2xx, 4xx or 5xx reply: {}",
                            smtpResponse.replaceAll("\\p{Cc}", "?"));
                }

                // Check response status.
                if (!response.isSuccess()) {
                    if (config.isIgnoreErrors()) {
                        log.warn("Webhook failed but ignoring errors: {}", response.getStatusCode());
                        return true; // Continue processing despite error.
                    } else {
                        // Send 451 temporary error.
                        connection.write(String.format(SmtpResponses.INTERNAL_ERROR_451, connection.getSession().getUID()));
                        return false; // Stop processing.
                    }
                }

                // 200 OK - continue processing.
                return true;
            }
        } catch (Exception e) {
            log.error("Error processing webhook: {}", e.getMessage());
            connection.write(String.format(SmtpResponses.INTERNAL_ERROR_451, connection.getSession().getUID()));
            return false;
        }

        return true; // No webhook configured, continue processing.
    }

    /**
     * Checks command rate limits for DoS protection.
     * <p>A command over the limit waits tarpitDelayMillis before it is served, so a connection sending flat out
     * runs at about the limit instead of being cut off. While the listener is under stress, or with no tarpit
     * delay, the connection is closed instead, so it does not hold a worker; the client tries again later.
     * <p>Whitelisted IPs are exempt from command rate limiting.
     *
     * @param stressed Tells if the listener is under stress.
     * @return True if command should be processed, false to disconnect.
     * @throws IOException Unable to communicate.
     */
    private boolean checkCommandRateLimits(BooleanSupplier stressed) throws IOException {
        // Whitelisted IPs bypass command rate limiting entirely.
        if (whitelisted) {
            return true;
        }

        int maxCommandsPerMinute = config.getMaxCommandsPerMinute();
        if (maxCommandsPerMinute <= 0) {
            return true;
        }
        int commandsPerMinute = commandRate.record();
        if (commandsPerMinute <= maxCommandsPerMinute) {
            return true;
        }

        String clientIp = connection.getSession().getFriendAddr();
        int delay = config.getTarpitDelayMillis();
        if (delay <= 0 || stressed.getAsBoolean()) {
            log.warn("Disconnecting {}: {} commands/min (limit: {}){}", clientIp, commandsPerMinute,
                    maxCommandsPerMinute, delay > 0 ? " while the server is under stress" : "");
            SmtpMetrics.incrementDosCommandFloodRejection();
            connection.getSmtpAuditContext().setTerminationReason("rate_limit");
            connection.write(SmtpResponses.TOO_MANY_COMMANDS_421 + " [" + connection.getSession().getUID() + "]");
            return false;
        }

        log.debug("Command rate limit exceeded for {}: {} commands/min (limit: {}), delaying {}ms",
                clientIp, commandsPerMinute, maxCommandsPerMinute, delay);
        SmtpMetrics.incrementDosTarpit();
        Sleep.nap(delay);
        return true;
    }
}
