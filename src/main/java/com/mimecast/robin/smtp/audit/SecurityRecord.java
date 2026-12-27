package com.mimecast.robin.smtp.audit;

import com.google.gson.Gson;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.session.Session;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Bounded, address-minimized per-message security record.
 */
public record SecurityRecord(
        UUID recordId,
        Instant recordedAt,
        String sessionUid,
        String messageId,
        String protocol,
        String direction,
        String policy,
        String outcome,
        Integer smtpStatus,
        List<String> requestIds,
        long messageBytes,
        long durationMillis,
        String detailsJson) {
    private static final Gson GSON = new Gson();
    private static final Pattern CONTROL = Pattern.compile("\\p{Cntrl}");
    private static final int MAX_VALUE_LENGTH = 255;
    private static final int MAX_SCANNERS = 32;
    private static final int MAX_RECIPIENTS = 100;
    private static final int MAX_LIST_ITEMS = 10;

    public static SecurityRecord pending(Session session, MessageEnvelope envelope, String protocol) {
        // PostgreSQL stores microseconds; the completion upsert must match the stored key exactly.
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        return create(UUID.randomUUID(), now, session, envelope, protocol,
                "processing", null, 0, 0, List.of(), List.of(), "");
    }

    public SecurityRecord complete(
            Session session,
            MessageEnvelope envelope,
            String finalProtocol,
            String finalOutcome,
            Integer finalSmtpStatus,
            long bytes,
            long duration) {
        List<Map<String, Object>> scanners = new ArrayList<>();
        List<String> ids = new ArrayList<>();
        String policyName = "";
        if (envelope != null) {
            for (Map<String, Object> scan : envelope.getScanResults().stream().limit(MAX_SCANNERS).toList()) {
                Map<String, Object> summary = scannerSummary(scan, ids);
                if (policyName.isEmpty() && summary.get("policy") instanceof String value) {
                    policyName = value;
                }
                if (!summary.isEmpty()) scanners.add(summary);
            }
        }
        return create(recordId, recordedAt, session, envelope, finalProtocol, finalOutcome, finalSmtpStatus,
                bytes, duration, scanners, ids, policyName);
    }

    private static SecurityRecord create(
            UUID id, Instant timestamp, Session session, MessageEnvelope envelope,
            String protocol, String outcome, Integer status,
            long bytes, long duration, List<Map<String, Object>> scanners, List<String> ids, String policy) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("record_version", 1);
        details.put("remote_ip", value(session.getFriendAddr()));
        details.put("remote_rdns", value(session.getFriendRdns()));
        details.put("remote_rbl", session.isFriendInRbl() ? value(session.getFriendRbl()) : "");
        details.put("helo", value(session.getEhlo() == null || session.getEhlo().isBlank()
                ? session.getHelo() : session.getEhlo()));
        details.put("tls", session.isStartTls());
        details.put("authenticated", session.isAuth());
        details.put("sender_domain", envelope == null ? "" : domain(envelope.getMail()));
        List<String> recipientDomains = new ArrayList<>();
        if (envelope != null) {
            for (String recipient : envelope.getRcpts().stream().limit(MAX_RECIPIENTS).toList()) {
                String domain = domain(recipient);
                if (!domain.isEmpty() && !recipientDomains.contains(domain)) recipientDomains.add(domain);
            }
        }
        details.put("recipient_domains", recipientDomains);
        details.put("recipient_count", envelope == null ? 0 : envelope.getRcpts().size());
        details.put("scanners", scanners);
        return new SecurityRecord(id, timestamp, value(session.getUID()),
                envelope == null ? "" : value(envelope.getMessageId()), value(protocol, 16),
                session.isOutbound() ? "outbound" : "inbound", value(policy, 128), value(outcome, 32), status,
                ids.stream().distinct().limit(MAX_SCANNERS).toList(), Math.max(0, bytes), Math.max(0, duration),
                GSON.toJson(details));
    }

    private static Map<String, Object> scannerSummary(Map<String, Object> scan, List<String> ids) {
        Map<String, Object> summary = new LinkedHashMap<>();
        copyScalar(scan, summary, "scanner", "request_id", "policy", "mode", "state", "action",
                "handling", "score", "infected", "verdict", "recommendation");
        if (scan.get("request_id") instanceof String requestId && !requestId.isBlank()) {
            ids.add(value(requestId));
        }

        if (scan.get("result") instanceof Map<?, ?> result) {
            Map<String, Object> resultSummary = new LinkedHashMap<>();
            copyScalar(result, resultSummary, "verdict", "recommendation", "action", "score", "infected");
            if (!resultSummary.isEmpty()) summary.put("result", resultSummary);
        }

        if (scan.get("viruses") instanceof Map<?, ?> viruses) {
            List<String> signatures = new ArrayList<>();
            for (Object names : viruses.values()) {
                if (!(names instanceof Collection<?> values)) continue;
                for (Object name : values) {
                    if (name instanceof String signature && signatures.size() < MAX_LIST_ITEMS) {
                        signatures.add(value(signature));
                    }
                }
            }
            if (!signatures.isEmpty()) summary.put("signatures", signatures);
        }

        if (scan.get("symbols") instanceof Map<?, ?> symbols) {
            Map<String, Object> topSymbols = new LinkedHashMap<>();
            symbols.entrySet().stream()
                    .filter(entry -> entry.getKey() instanceof String && finite(entry.getValue()))
                    .sorted(Comparator.comparingDouble(entry -> -Math.abs(((Number) entry.getValue()).doubleValue())))
                    .limit(MAX_LIST_ITEMS)
                    .forEach(entry -> topSymbols.put(value((String) entry.getKey()), entry.getValue()));
            if (!topSymbols.isEmpty()) summary.put("symbols", topSymbols);
        }
        return summary;
    }

    private static void copyScalar(Map<?, ?> source, Map<String, Object> target, String... keys) {
        for (String key : keys) {
            Object value = source.get(key);
            if (value instanceof String text) {
                target.put(key, value(text));
            } else if (value instanceof Boolean || finite(value)) {
                target.put(key, value);
            }
        }
    }

    private static boolean finite(Object value) {
        return value instanceof Number number && Double.isFinite(number.doubleValue());
    }

    private static String domain(String address) {
        if (address == null) return "";
        String normalized = address.replace("<", "").replace(">", "").trim();
        int separator = normalized.lastIndexOf('@');
        return separator < 0 || separator == normalized.length() - 1
                ? "" : value(normalized.substring(separator + 1).toLowerCase(Locale.ROOT));
    }

    private static String value(String input) {
        return value(input, MAX_VALUE_LENGTH);
    }

    private static String value(String input, int maxLength) {
        if (input == null) return "";
        String bounded = input.length() > maxLength ? input.substring(0, maxLength) : input;
        return CONTROL.matcher(bounded).replaceAll("_");
    }
}