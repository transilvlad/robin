package com.mimecast.robin.smtp.extension.server;

import com.mimecast.robin.config.server.ProxyRule;
import com.mimecast.robin.config.server.ScenarioConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.sasl.DovecotUserLookupNative;
import com.mimecast.robin.auth.SqlAuthManager;
import com.mimecast.robin.sasl.SqlUserLookup;
import com.mimecast.robin.sasl.RecipientDirectory;
import com.mimecast.robin.smtp.security.SubmissionLimits;
import com.mimecast.robin.smtp.ProxyEmailDelivery;
import com.mimecast.robin.smtp.SmtpResponses;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.security.BlackholeMatcher;
import com.mimecast.robin.smtp.security.ProxyMatcher;
import com.mimecast.robin.smtp.session.EmailDirection;
import com.mimecast.robin.smtp.session.Session;
import com.mimecast.robin.smtp.verb.MailVerb;
import com.mimecast.robin.smtp.verb.Verb;
import com.mimecast.robin.storage.LocalStorageProcessor;
import com.mimecast.robin.util.Magic;

import javax.mail.internet.InternetAddress;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

/**
 * RCPT extension processor.
 */
public class ServerRcpt extends ServerMail {

    /**
     * Recipients limit.
     */
    private int recipientsLimit = 100;

    /**
     * RCPT processor.
     *
     * @param connection Connection instance.
     * @param verb       Verb instance.
     * @return Boolean.
     * @throws IOException Unable to communicate.
     */
    @Override
    public boolean process(Connection connection, Verb verb) throws IOException {
        super.process(connection, verb);
        if (!SubmissionLimits.check(connection, SubmissionLimits.Resource.RECIPIENTS, 1)) return false;

        // Check recipients limit before adding new recipient.
        if (connection.getSession().getEnvelopes().getLast().getRcpts().size() >= recipientsLimit) {
            connection.write(String.format(SmtpResponses.RECIPIENTS_LIMIT_EXCEEDED_452, connection.getSession().getUID()));
            return false;
        }

        // Get MAIL FROM for matching logic (extracted to avoid duplication).
        String mailFrom = getMailFrom(connection);

        // Check for blackhole first to avoid processing bot addresses that will be blackholed.
        boolean blackholedRecipient = BlackholeMatcher.shouldBlackhole(
                connection.getSession().getFriendAddr(),
                connection.getSession().getEhlo(),
                mailFrom,
                getAddress().getAddress(),
                Config.getServer().getBlackholeConfig());

        // Check for bot address match and record it (skip if blackholed).
        if (!blackholedRecipient) {
            checkBotAddress(connection);
        }

        // If this is a bot address, skip user validation and accept.
        String recipientAddress = getAddress().getAddress();
        if (!connection.getSession().getEnvelopes().isEmpty() && 
            connection.getSession().getEnvelopes().getLast().isBotAddress(recipientAddress)) {
            // Add recipient to envelope for proper DATA processing.
            connection.getSession().getEnvelopes().getLast().addRcpt(recipientAddress);
            connection.write(String.format(SmtpResponses.RECIPIENT_OK_250, connection.getSession().getUID()));
            return true;
        }

        // Check scenarios FIRST - allows custom responses before SQL validation.
        // This enables test scenarios (tempfail/permfail addresses) to work with userLookup enabled.
        Optional<ScenarioConfig> scenarioOpt = connection.getScenario();
        if (scenarioOpt.isPresent() && scenarioOpt.get().getRcpt() != null) {
            for (Map<String, String> entry : scenarioOpt.get().getRcpt()) {
                if (getAddress() != null && getAddress().getAddress().matches(entry.get("value"))) {
                    String response = entry.get("response");
                    // Only add recipient if response is success and not blackholed.
                    if (response.startsWith("2") && !connection.getSession().getEnvelopes().isEmpty() && !blackholedRecipient) {
                        connection.getSession().getEnvelopes().getLast().addRcpt(getAddress().getAddress());
                    }
                    connection.write(response);
                    return response.startsWith("2");
                }
            }
        }

        // Check for proxy rule match first (only first matching rule proxies).
        Optional<ProxyRule> proxyRule = ProxyMatcher.findMatchingRule(
                connection.getSession().getFriendAddr(),
                connection.getSession().getEhlo(),
                mailFrom,
                getAddress().getAddress(),
                connection.getSession().isInbound(),
                Config.getServer().getProxy());

        // If proxy rule matches, handle proxy connection.
        if (proxyRule.isPresent()) {
            return handleProxyRecipient(connection, proxyRule.get());
        }

        if (RecipientDirectory.isEnabled() && !blackholedRecipient) {
            try {
                Map<String, Boolean> routes = getRecipientDirectory().resolve(recipientAddress,
                        connection.getSession().isInbound());
                var envelope = connection.getSession().getEnvelopes().getLast();
                var expanded = new java.util.HashSet<>(envelope.getRcpts());
                expanded.addAll(routes.keySet());
                if (expanded.size() > Math.min(recipientsLimit, RecipientDirectory.configuredMaxRecipients())) {
                    connection.write("452 4.5.3 Recipient expansion limit exceeded");
                    return false;
                }
                var relay = Config.getServer().getRelay();
                if (routes.containsValue(false) && (!relay.getBooleanProperty("enabled")
                        || !relay.getBooleanProperty("outboundEnabled")
                        || !relay.getBooleanProperty("outboundMxEnabled"))) {
                    connection.write("451 4.3.0 External recipient transport is unavailable");
                    return false;
                }
                if (routes.containsValue(true) && !Config.getServer().getDovecot().getSaveLmtp().isEnabled()
                        && !Config.getServer().getDovecot().getSaveLda().isEnabled()
                        && !Config.getServer().getStalwart().isEnabled()) {
                    connection.write("451 4.3.0 Local recipient transport is unavailable");
                    return false;
                }
                int extraRecipients = Math.max(0, expanded.size() - envelope.getRcpts().size() - 1);
                if (extraRecipients > 0 && !SubmissionLimits.check(connection,
                        SubmissionLimits.Resource.RECIPIENTS, extraRecipients)) return false;
                envelope.addRoutedRecipients(routes);
                connection.write(String.format(SmtpResponses.RECIPIENT_OK_250, connection.getSession().getUID()));
                return true;
            } catch (RecipientDirectory.RoutingException e) {
                log.warn("Recipient routing rejected: {}", e.getMessage());
                connection.write(e.isLimit() ? "452 4.5.3 Recipient expansion limit exceeded"
                        : "550 5.1.1 Recipient routing is not permitted");
                return false;
            } catch (IllegalStateException | IllegalArgumentException e) {
                log.error("Recipient directory unavailable: {}", e.getMessage());
                connection.write("451 4.3.0 Recipient directory is unavailable");
                return false;
            }
        }

        // When receiving inbound email.
        if (connection.getSession().isInbound()) {
            // Validate recipient against user database if both auth and userLookup are enabled.
            if (Config.getServer().getDovecot().isAuth() && Config.getServer().getDovecot().isUserLookup()) {
                if (Config.getServer().getDovecot().isAuthSqlEnabled()) {
                    SqlUserLookup lookup = SqlAuthManager.getUserLookup();
                    if (lookup == null) {
                        log.error("SQL user lookup requested but SqlAuthManager not initialized");
                        connection.write(String.format(SmtpResponses.INTERNAL_ERROR_451, connection.getSession().getUID()));
                        return false;
                    }
                    try {
                        String recipientEmail = new MailVerb(verb).getAddress().getAddress();

                        // Domain check: reject if the domain is not served here.
                        String domain = recipientEmail.substring(recipientEmail.indexOf('@') + 1);
                        if (!lookup.isDomainServed(domain)) {
                            connection.write(String.format(SmtpResponses.UNKNOWN_DOMAIN_550, connection.getSession().getUID()));
                            return false;
                        }

                        // Alias resolution: resolve alias to real destination.
                        Optional<String> alias = lookup.resolveAlias(recipientEmail);
                        String resolvedEmail = alias.orElse(recipientEmail);

                        if (lookup.lookup(resolvedEmail).isEmpty()) {
                            connection.write(String.format(SmtpResponses.UNKNOWN_MAILBOX_550, connection.getSession().getUID()));
                            return false;
                        }
                    } catch (Exception e) {
                        log.error("SQL user lookup error: {}", e.getMessage());
                        connection.write(String.format(SmtpResponses.INTERNAL_ERROR_451, connection.getSession().getUID()));
                        return false;
                    }
                } else {
                    try (DovecotUserLookupNative dovecotUserLookupNative = new DovecotUserLookupNative(Path.of(Config.getServer().getDovecot().getAuthSocket().getUserdb()))) {
                        if (!dovecotUserLookupNative.validate(new MailVerb(verb).getAddress().getAddress(), "smtp")) {
                            connection.write(String.format(SmtpResponses.UNKNOWN_MAILBOX_550, connection.getSession().getUID()));
                            return false;
                        }
                    } catch (Exception e) {
                        log.error("Dovecot user lookup error: {}", e.getMessage());
                        connection.write(String.format(SmtpResponses.INTERNAL_ERROR_451, connection.getSession().getUID()));
                        return false;
                    }
                }
            }
            // Refused for this recipient alone, as the message could only be refused for all of them.
            if (!blackholedRecipient && Config.getServer().getStorage().getBooleanProperty("localMailbox")
                    && !LocalStorageProcessor.hasMailbox(recipientAddress)) {
                log.info("No local mailbox can be named after the recipient: {}", recipientAddress);
                connection.write(String.format(SmtpResponses.UNKNOWN_MAILBOX_550, connection.getSession().getUID()));
                return false;
            }
            // Note: Scenarios are checked early (before SQL validation) so no need for
            // separate scenario handling here - they've already been processed above.
        }

        // Accept all, but only add recipient if not blackholed.
        if (!connection.getSession().getEnvelopes().isEmpty() && !blackholedRecipient) {
            connection.getSession().getEnvelopes().getLast().addRcpt(getAddress().getAddress());
        }

        // If recipient was blackholed, mark the envelope as blackholed if it has no recipients.
        if (blackholedRecipient && !connection.getSession().getEnvelopes().isEmpty()) {
            if (connection.getSession().getEnvelopes().getLast().getRcpts().isEmpty()) {
                connection.getSession().getEnvelopes().getLast().setBlackholed(true);
            }
        }

        connection.write(String.format(SmtpResponses.RECIPIENT_OK_250, connection.getSession().getUID()));

        return true;
    }

    protected RecipientDirectory getRecipientDirectory() {
        return RecipientDirectory.configured();
    }

    /**
     * Gets MAIL FROM address from the current envelope.
     * <p>Helper method to avoid code duplication in proxy and blackhole checks.
     *
     * @param connection Connection instance.
     * @return MAIL FROM address or null if no envelope exists.
     */
    private String getMailFrom(Connection connection) {
        if (!connection.getSession().getEnvelopes().isEmpty()) {
            return connection.getSession().getEnvelopes().getLast().getMail();
        }
        return null;
    }

    /**
     * Handles a recipient that matches a proxy rule.
     *
     * @param connection Connection instance.
     * @param rule       Proxy rule that matched.
     * @return Boolean indicating success.
     * @throws IOException Unable to communicate.
     */
    private boolean handleProxyRecipient(Connection connection, ProxyRule rule) throws IOException {
        if (connection.getSession().getEnvelopes().isEmpty()) {
            log.warn("No envelope available for proxy recipient");
            connection.write(String.format(SmtpResponses.INTERNAL_ERROR_451, connection.getSession().getUID()));
            return false;
        }

        // Get or create proxy connection from session (for connection reuse).
        ProxyEmailDelivery proxyConnection = connection.getSession().getProxyConnection(rule);

        // If no connection exists for this rule, establish new connection.
        if (proxyConnection == null) {
            proxyConnection = establishProxyConnection(connection, rule);
            connection.getSession().setProxyConnection(rule, proxyConnection);
        } else {
            log.debug("Reusing existing proxy connection for rule - Host: {}", rule.getHost());
        }

        // Check if it's a failed connection, this one or one from a previous match.
        if (!proxyConnection.isConnected()) {
            connection.write(String.format(SmtpResponses.INTERNAL_ERROR_451, connection.getSession().getUID()));
            return false;
        }

        try {
            // Prepare connection for this envelope if it's a new envelope.
            proxyConnection.prepareForEnvelope(connection.getSession().getEnvelopes().getLast());

            // Send RCPT TO to proxy server.
            String proxyResponse = proxyConnection.sendRcpt(getAddress().getAddress());
            log.debug("Proxy RCPT response: {}", proxyResponse);

            // Add recipient to local envelope for tracking, unless the proxy server refused it.
            if (proxyResponse.startsWith("250")) {
                connection.getSession().getEnvelopes().getLast().addRcpt(getAddress().getAddress());
            }

            // Forward the proxy server's response to client.
            connection.write(proxyResponse + " [" + connection.getSession().getUID() + "]");
            return proxyResponse.startsWith("250");

        } catch (IOException e) {
            log.error("Failed to send RCPT to proxy: {}", e.getMessage());
            connection.write(String.format(SmtpResponses.INTERNAL_ERROR_451, connection.getSession().getUID()));
            return false;
        }
    }

    /**
     * Establishes a new proxy connection.
     *
     * @param connection Connection instance.
     * @param rule       Proxy rule.
     * @return ProxyEmailDelivery instance.
     */
    private ProxyEmailDelivery establishProxyConnection(Connection connection, ProxyRule rule) {
        // Create proxy session.
        Session proxySession = new Session();
        proxySession.setDirection(EmailDirection.OUTBOUND);
        proxySession.setMx(java.util.Collections.singletonList(rule.getHost()));
        proxySession.setPort(rule.getPort());

        // Set protocol-specific parameters.
        String protocol = rule.getProtocol();
        if ("lmtp".equalsIgnoreCase(protocol)) {
            proxySession.setLhlo(Config.getServer().getHostname());
        } else {
            proxySession.setEhlo(Config.getServer().getHostname());
        }

        proxySession.setTlsRequired(rule.isTls());

        // Create proxy delivery and connect.
        ProxyEmailDelivery proxyConnection = new ProxyEmailDelivery(proxySession, connection.getSession().getEnvelopes().getLast());
        try {
            // Set authentication if configured.
            if (rule.hasAuth()) {
                proxySession.setAuth(true);
                proxySession.setUsername(Magic.configMagicReplace(rule.getAuthUsername(), proxySession));
                proxySession.setPassword(Magic.configMagicReplace(rule.getAuthPassword(), proxySession));
            }
            proxyConnection.connect();
        } catch (IOException | IllegalStateException e) {
            // Kept unconnected, so that the session's later matches are refused without connecting again.
            log.error("Failed to connect to proxy {}:{}: {}", rule.getHost(), rule.getPort(), e.getMessage());
        }
        return proxyConnection;
    }

    /**
     * Sets recipients limit.
     *
     * @param limit Limit value.
     * @return ServerMail instance.
     */
    public ServerRcpt setRecipientsLimit(int limit) {
        this.recipientsLimit = limit;
        return this;
    }

    /**
     * Checks if the recipient address matches any bot patterns and records matches.
     * <p>Bot addresses are matched against configured patterns with domain and IP restrictions.
     * <p>If a match is found, the bot address and bot name are recorded in the envelope.
     *
     * @param connection Connection instance.
     * @throws IOException RCPT address parsing problem.
     */
    private void checkBotAddress(Connection connection) throws IOException {
        if (connection.getSession().getEnvelopes().isEmpty()) {
            return;
        }

        String recipientAddress = getAddress().getAddress();
        if (recipientAddress == null || recipientAddress.isEmpty()) {
            return;
        }

        // Get bot configuration.
        var botConfig = Config.getServer().getBots();
        var botDefinitions = botConfig.getBots();

        if (botDefinitions.isEmpty()) {
            return; // No bots configured.
        }

        // Get remote IP.
        String remoteIp = connection.getSession().getFriendAddr();

        // Check each bot definition.
        for (var botDef : botDefinitions) {
            // Check if address matches pattern.
            if (!botDef.matchesAddress(recipientAddress)) {
                continue;
            }

            // Check authorization (IP or token).
            if (!botDef.isAuthorized(recipientAddress, remoteIp)) {
                log.debug("Bot address {} matched pattern but not authorized (IP: {})",
                        recipientAddress, remoteIp);
                continue;
            }

            // A bot for authenticated senders only, such as spam and ham reporting, ignores others.
            if (botDef.isRequireAuth() && !connection.getSession().isAuth()) {
                log.debug("Bot address {} matched pattern but the sender is not authenticated (IP: {})",
                        recipientAddress, remoteIp);
                continue;
            }

            // All checks passed - record the bot address.
            String botName = botDef.getBotName();
            connection.getSession().getEnvelopes().getLast()
                    .addBotAddress(recipientAddress, botName);

            log.info("Bot address matched: {} -> bot: {} from IP: {}",
                    recipientAddress, botName, remoteIp);
        }
    }

    /**
     * Gets RCPT TO address.
     *
     * @return Address instance.
     * @throws IOException RCPT address parsing problem.
     */
    @Override
    public InternetAddress getAddress() throws IOException {
        if (address == null) {
            address = new MailVerb(verb).getAddress();
        }

        return address;
    }
}
