package com.mimecast.robin.smtp.audit;

import com.google.gson.Gson;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.metrics.SmtpMetrics;
import com.mimecast.robin.smtp.session.Session;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Collects bounded SMTP lifecycle data and emits one structured record per completed
 * message and connection, plus credential verification successes after admission.
 */
public final class SmtpAuditContext {
    private static final Logger AUDIT_LOG = LogManager.getLogger("com.mimecast.robin.audit");
    private static final Gson GSON = new Gson();
    private static final int MAX_USERNAME_CODE_POINTS = 256;

    private final long connectionStartedNanos = System.nanoTime();
    private final String listener;
    private final AtomicBoolean connectionRecorded = new AtomicBoolean();

    private int commandCount;
    private int acceptedMessages;
    private int rejectedMessages;
    private long messageBytes;
    private int lastSmtpStatus;
    private String terminationReason = "client_disconnect";
    private String exceptionType = "";

    public SmtpAuditContext(String listener) {
        this.listener = value(listener);
    }

    /**
     * Records one SMTP command received from the peer.
     */
    public synchronized void recordCommand() {
        commandCount++;
    }

    /**
     * Records the last SMTP response status sent to the peer.
     *
     * @param response Raw SMTP response bytes.
     */
    public synchronized void recordResponse(byte[] response) {
        if (response == null || response.length < 3) {
            return;
        }
        String prefix = new String(response, 0, 3, StandardCharsets.US_ASCII);
        if (Character.isDigit(prefix.charAt(0))
                && Character.isDigit(prefix.charAt(1))
                && Character.isDigit(prefix.charAt(2))) {
            lastSmtpStatus = Integer.parseInt(prefix);
        }
    }

    /**
     * Sets the reason the SMTP connection processing loop ended.
     */
    public synchronized void setTerminationReason(String reason) {
        terminationReason = value(reason);
    }

    /**
     * Records an exception that terminated connection processing.
     */
    public synchronized void setException(Throwable error) {
        terminationReason = "exception";
        exceptionType = error == null ? "" : value(error.getClass().getSimpleName());
    }

    /**
     * Emits a credential verification success after submission admission, independently
     * of the eventual connection outcome. The caller supplies the verified identity.
     *
     * @param session Accepted SMTP server session.
     * @param username Verified username, normalized only as required by its backend.
     * @param authMethod Accepted SMTP authentication mechanism.
     */
    public void recordAuthenticationSuccess(Session session, String username, String authMethod) {
        if (!session.isAuth() || username == null) {
            return;
        }
        int end = username.offsetByCodePoints(0,
                Math.min(MAX_USERNAME_CODE_POINTS, username.codePointCount(0, username.length())));
        AUDIT_LOG.info(
                "event=authentication_success protocol=smtp remote_ip={} username={} auth_method={} "
                        + "observed_at={} session_uid={}{}",
                authenticationToken(session.getFriendAddr(), 64),
                quotedUsername(username.substring(0, end)),
                authenticationToken(authMethod, 32),
                Instant.now(),
                authenticationToken(session.getUID(), 64),
                end < username.length() ? " username_truncated=true" : "");
    }

    /**
     * Emits one terminal outcome for a DATA or final BDAT command.
     */
    public synchronized void recordMessage(
            Session session,
            MessageEnvelope envelope,
            String protocol,
            String successfulOutcome,
            boolean processed,
            long bytes,
            long durationMillis) {
        String outcome = resolveOutcome(successfulOutcome, processed, lastSmtpStatus);
        if (isAccepted(outcome)) {
            acceptedMessages++;
        } else {
            rejectedMessages++;
        }
        messageBytes += Math.max(0, bytes);

        SmtpMetrics.incrementMessageOutcome(outcome, value(protocol));
        SmtpMetrics.recordMessageDuration(outcome, durationMillis);

        AUDIT_LOG.info(
                "event=message_outcome session_uid={} direction={} protocol={} outcome={} smtp_status={} "
                        + "message_id={} sender_domain={} recipient_domains={} recipient_count={} bytes={} duration_ms={} "
                        + "scanner_results={}",
                value(session.getUID()),
                session.isOutbound() ? "outbound" : "inbound",
                value(protocol),
                outcome,
                statusValue(),
                envelope == null ? "" : value(envelope.getMessageId()),
                envelope == null ? "" : domain(envelope.getMail()),
                envelope == null ? "" : recipientDomains(envelope),
                envelope == null ? 0 : envelope.getRcpts().size(),
                Math.max(0, bytes),
                Math.max(0, durationMillis),
                scannerResults(envelope));
    }

    /**
     * Emits the connection summary once.
     */
    public void recordConnection(Session session) {
        if (!connectionRecorded.compareAndSet(false, true)) {
            return;
        }

        long durationMillis = (System.nanoTime() - connectionStartedNanos) / 1_000_000;
        int commands;
        int accepted;
        int rejected;
        long bytes;
        int status;
        String reason;
        String exception;
        synchronized (this) {
            commands = commandCount;
            accepted = acceptedMessages;
            rejected = rejectedMessages;
            bytes = messageBytes;
            status = lastSmtpStatus;
            reason = terminationReason;
            exception = exceptionType;
        }

        SmtpMetrics.incrementConnectionOutcome(listener, reason);
        SmtpMetrics.recordConnectionDuration(listener, durationMillis);

        AUDIT_LOG.info(
                "event=connection_outcome session_uid={} remote_ip={} remote_rdns={} listener={} direction={} "
                        + "tls={} authenticated={} commands={} envelopes={} accepted={} rejected={} bytes={} "
                        + "smtp_status={} termination_reason={} exception_type={} duration_ms={}",
                value(session.getUID()),
                value(session.getFriendAddr()),
                value(session.getFriendRdns()),
                listener,
                session.isOutbound() ? "outbound" : "inbound",
                session.isStartTls(),
                session.isAuth(),
                commands,
                session.getEnvelopes().size(),
                accepted,
                rejected,
                bytes,
                status == 0 ? "" : status,
                reason,
                exception,
                Math.max(0, durationMillis));
    }

    /**
     * @return Number of SMTP commands received on this connection.
     */
    public synchronized int getCommandCount() {
        return commandCount;
    }

    /**
     * @return Number of accepted terminal DATA/BDAT outcomes.
     */
    public synchronized int getAcceptedMessages() {
        return acceptedMessages;
    }

    /**
     * @return Number of rejected terminal DATA/BDAT outcomes.
     */
    public synchronized int getRejectedMessages() {
        return rejectedMessages;
    }

    /**
     * @return Total message bytes observed in terminal DATA/BDAT outcomes.
     */
    public synchronized long getMessageBytes() {
        return messageBytes;
    }

    /**
     * @return Last SMTP response status sent to the peer, or zero if none.
     */
    public synchronized int getLastSmtpStatus() {
        return lastSmtpStatus;
    }

    /**
     * @return Bounded reason the connection processing loop ended.
     */
    public synchronized String getTerminationReason() {
        return terminationReason;
    }

    private String resolveOutcome(String successfulOutcome, boolean processed, int smtpStatus) {
        if (smtpStatus >= 500) {
            return "perm_rejected";
        }
        if (smtpStatus >= 400) {
            return "temp_rejected";
        }
        if (!processed) {
            return "failed";
        }
        return value(successfulOutcome);
    }

    private boolean isAccepted(String outcome) {
        return "accepted".equals(outcome)
                || "blackholed".equals(outcome)
                || "proxied".equals(outcome);
    }

    private String statusValue() {
        return lastSmtpStatus == 0 ? "" : Integer.toString(lastSmtpStatus);
    }

    private static String scannerResults(MessageEnvelope envelope) {
        if (envelope == null || envelope.getScanResults().isEmpty()) {
            return "[]";
        }
        List<Map<String, Object>> summaries = new ArrayList<>();
        for (var result : envelope.getScanResults()) {
            Map<String, Object> summary = new LinkedHashMap<>();
            copy(result, summary, "scanner", "request_id", "policy", "mode", "state", "action");
            Object resultValue = result.get("result");
            if (resultValue instanceof Map<?, ?> details) {
                copy(details, summary, "verdict", "recommendation");
            } else {
                copy(result, summary, "verdict", "recommendation", "score", "infected");
            }
            Object errorValue = result.get("error");
            if (errorValue instanceof Map<?, ?> error) {
                Map<String, Object> failure = new LinkedHashMap<>();
                copy(error, failure, "code", "type");
                copy(error, failure, "http_status");
                if (!failure.isEmpty()) {
                    summary.put("error", failure);
                }
            }
            copy(result, summary, "handling");
            if (!summary.isEmpty()) {
                summaries.add(summary);
            }
        }
        return GSON.toJson(summaries);
    }

    private static void copy(
            Map<?, ?> source,
            Map<String, Object> target,
            String... keys) {
        for (String key : keys) {
            Object value = source.get(key);
            if (value instanceof String || value instanceof Number || value instanceof Boolean) {
                target.put(key, value);
            }
        }
    }

    private static String recipientDomains(MessageEnvelope envelope) {
        Set<String> domains = new LinkedHashSet<>();
        for (String recipient : envelope.getRcpts()) {
            String domain = domain(recipient);
            if (!domain.isEmpty()) {
                domains.add(domain);
            }
        }
        return String.join(",", domains);
    }

    private static String domain(String address) {
        if (address == null) {
            return "";
        }
        String normalized = address.replace("<", "").replace(">", "").trim();
        int separator = normalized.lastIndexOf('@');
        if (separator < 0 || separator == normalized.length() - 1) {
            return "";
        }
        return value(normalized.substring(separator + 1).toLowerCase(Locale.ROOT));
    }

    private static String value(String input) {
        if (input == null) {
            return "";
        }
        return input.replaceAll("[^A-Za-z0-9._,:@+/-]", "_");
    }

    private static String authenticationToken(String input, int limit) {
        if (input == null) {
            return "";
        }
        return input.substring(0, Math.min(input.length(), limit)).replaceAll("[^A-Za-z0-9._:%-]", "_");
    }

    private static String quotedUsername(String username) {
        StringBuilder quoted = new StringBuilder("\"");
        for (int i = 0; i < username.length(); i++) {
            char c = username.charAt(i);
            switch (c) {
                case '"' -> quoted.append("\\\"");
                case '\\' -> quoted.append("\\\\");
                case '\n' -> quoted.append("\\n");
                case '\r' -> quoted.append("\\r");
                case '\t' -> quoted.append("\\t");
                default -> {
                    if (Character.isISOControl(c) || c == '\u2028' || c == '\u2029') {
                        quoted.append(String.format("\\u%04x", (int) c));
                    } else {
                        quoted.append(c);
                    }
                }
            }
        }
        return quoted.append('"').toString();
    }
}
