package com.mimecast.robin.storage;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.reflect.TypeToken;
import com.mimecast.robin.config.server.ScannerConfig;
import com.mimecast.robin.config.server.ScannerConfig.Policy;
import com.mimecast.robin.config.server.ScannerConfig.Stage;
import com.mimecast.robin.config.server.ScannerConfig.Step;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.mime.EmailParser;
import com.mimecast.robin.scanners.ExternalScannerClient;
import com.mimecast.robin.scanners.RspamdMessageMutations;
import com.mimecast.robin.scanners.ScanRequest;
import com.mimecast.robin.scanners.ScannerAvailability;
import com.mimecast.robin.scanners.ScannerProtocol;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.MessageSource;
import com.mimecast.robin.smtp.SmtpResponses;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.metrics.SmtpMetrics;
import org.apache.commons.validator.routines.InetAddressValidator;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Storage processor running recipient-scoped external scanner chains after local scanning and before delivery.
 */
public final class ScannerStorageProcessor extends AbstractStorageProcessor {
    private static final Logger log = LogManager.getLogger(ScannerStorageProcessor.class);
    private static final Gson GSON = new Gson();
    private static final Type MAP_TYPE = new TypeToken<Map<String, Object>>() { }.getType();
    // One for all messages, so that each knows of a stage that stopped answering another.
    private static final ExternalScannerClient.Transport CLIENT = new ScannerAvailability(ExternalScannerClient::scan);

    private final ExternalScannerClient.Transport transport;

    /**
     * Constructs a new ScannerStorageProcessor using the HTTPS scanner client.
     */
    public ScannerStorageProcessor() {
        this(CLIENT);
    }

    /**
     * Constructs a new ScannerStorageProcessor with a custom transport.
     *
     * @param transport Scanner transport.
     */
    ScannerStorageProcessor(ExternalScannerClient.Transport transport) {
        this.transport = transport;
    }

    private record Header(String name, String value) {
    }

    private record Outcome(String action, List<Header> headers) {
    }

    /**
     * Scans each recipient group and applies the strictest decision to the transaction.
     *
     * @param connection  Connection instance.
     * @param emailParser EmailParser instance.
     * @return True if delivery may continue, false if a rejection or deferral was sent.
     * @throws IOException If the message cannot be read or rewritten.
     */
    @Override
    protected boolean processInternal(Connection connection, EmailParser emailParser) throws IOException {
        ScannerConfig config = Config.getServer().getScanners();
        if (!config.isEnabled()) {
            return true;
        }
        var session = connection.getSession();
        MessageEnvelope envelope = session.getEnvelopes().getLast();
        String direction = session.isOutbound() ? "outbound" : "inbound";
        Map<Policy, List<String>> groups = new LinkedHashMap<>();
        boolean unscanned = false;
        for (String recipient : envelope.getRcpts()) {
            Policy policy = config.getPolicy(recipient, direction);
            if (policy == null) {
                unscanned = true;
            } else {
                groups.computeIfAbsent(policy, ignored -> new ArrayList<>()).add(recipient);
            }
        }
        if (groups.isEmpty()) {
            return true;
        }
        boolean storedWithScans = storedWithScans(connection);

        List<Outcome> outcomes = new ArrayList<>();
        if (unscanned) {
            outcomes.add(new Outcome("none", List.of()));
        }
        // No scanner-proposed headers are applied until every recipient group has a decision.
        for (var group : groups.entrySet()) {
            outcomes.add(scan(config, group.getKey(), group.getValue(), connection, envelope, direction,
                    storedWithScans));
        }
        String action = "none";
        for (Outcome outcome : outcomes) {
            if (rank(outcome.action()) > rank(action)) {
                action = outcome.action();
            }
        }
        if (action.equals("reject") || action.equals("defer")) {
            return refuse(connection, action);
        }

        // Senders must not be able to supply headers that look like an enforced scanner's verdict.
        Set<String> strip = new HashSet<>();
        groups.keySet().stream().filter(policy -> !policy.observe())
                .forEach(policy -> strip.addAll(policy.allowedHeaders()));
        List<Header> headers = outcomes.getFirst().headers();
        if (outcomes.stream().map(Outcome::headers).distinct().count() > 1) {
            // One message copy serves every recipient, so differing tags would leak one policy's result to
            // another. Deferring would repeat on every retry, so deliver without any scanner tags instead.
            log.warn("External scanner recipient policies propose different message headers; delivering untagged");
            headers = List.of();
        }
        if (!strip.isEmpty() || !headers.isEmpty()) {
            RspamdMessageMutations.applyExternalHeaders(envelope, strip,
                    headers.stream().map(header -> new String[]{header.name(), header.value()}).toList());
        }
        return true;
    }

    /**
     * Tells whether the message is stored in local mailboxes with the scans that checked it, as inbound messages
     * are when the local mailbox is enabled.
     *
     * @param connection Connection instance.
     * @return True if the stored copies need the hash of the message the scanners received.
     */
    private static boolean storedWithScans(Connection connection) {
        return Config.getServer().getStorage().getBooleanProperty("localMailbox")
                && !connection.getSession().isOutbound();
    }

    private Outcome scan(ScannerConfig config, Policy policy, List<String> recipients, Connection connection,
                         MessageEnvelope envelope, String direction, boolean storedWithScans) throws IOException {
        JsonArray previous = new JsonArray();
        List<Header> headers = new ArrayList<>();
        String finalAction = "none";
        for (int stageIndex = 0; stageIndex < policy.stages().size(); stageIndex++) {
            Step step = policy.stages().get(stageIndex);
            Stage stage = config.getStage(step.stage());
            String onFailure = step.onFailure() == null ? policy.onFailure() : step.onFailure();
            String onInconclusive = step.onInconclusive() == null
                    ? policy.onInconclusive() : step.onInconclusive();
            String requestId = UUID.randomUUID().toString();
            String verdict = "failed";
            String action;
            boolean continueChain;
            JsonObject history = new JsonObject();
            history.addProperty("stage_id", stage.id());
            Map<String, Object> record = new LinkedHashMap<>();
            record.put("scanner", stage.id());
            record.put("request_id", requestId);
            record.put("policy", policy.id());
            record.put("mode", policy.observe() ? "observe" : "enforce");
            record.put("recipients", List.copyOf(recipients));
            try {
                ScanRequest request = request(requestId, envelope, recipients, connection, direction, policy, step,
                        previous, stage.maxMessageBytes());
                JsonObject response = transport.scan(stage, request);
                ScannerProtocol.validateResponse(response, requestId);
                // Only copies stored in local mailboxes name the scans that checked them, by the hash of the
                // bytes each scanner received.
                if (storedWithScans && request.getMessageSha256() != null) {
                    record.put("message_sha256", request.getMessageSha256());
                }
                String state = response.get("state").getAsString();
                record.put("state", state);
                history.addProperty("state", state);
                if (state.equals("failed")) {
                    record.put("error", GSON.fromJson(response.get("error"), MAP_TYPE));
                    action = failureAction(onFailure);
                    continueChain = onFailure.equals("continue");
                    SmtpMetrics.incrementEmailScannerFailure();
                    log.warn("External scanner {} failed for policy {}", stage.id(), policy.id());
                } else {
                    JsonObject result = response.getAsJsonObject("result");
                    record.put("result", GSON.fromJson(result, MAP_TYPE));
                    history.add("result", result);
                    verdict = result.get("verdict").getAsString();
                    if (verdict.equals("inconclusive")) {
                        action = failureAction(onInconclusive);
                        continueChain = onInconclusive.equals("continue");
                    } else {
                        String recommendation = result.get("recommendation").getAsString();
                        action = policy.actions().getOrDefault(recommendation, recommendation);
                        if (action.equals("hold") || action.equals("quarantine")) {
                            record.put("policy_error", "unsupported_action");
                            // The scanner wants the message kept from its recipients, so a stage that lets
                            // mail pass when it fails must not deliver it as if nothing was found.
                            String wanted = action;
                            action = onFailure.equals("continue") ? "defer" : onFailure;
                            continueChain = policy.observe() && onFailure.equals("continue");
                            SmtpMetrics.incrementEmailScannerFailure();
                            log.warn("External scanner {} recommends {}, which policy {} does not map to an action: {}",
                                    stage.id(), wanted, policy.id(), policy.observe() ? "observed only" : action);
                        } else {
                            continueChain = step.continueOn().contains(verdict);
                        }
                        if (!policy.observe() && action.equals("tag") && result.has("headers")) {
                            for (JsonElement element : result.getAsJsonArray("headers")) {
                                JsonObject header = element.getAsJsonObject();
                                String name = header.get("name").getAsString().toLowerCase(Locale.ROOT);
                                if (policy.allowedHeaders().contains(name)) {
                                    headers.add(new Header(name, header.get("value").getAsString()));
                                }
                            }
                        }
                    }
                }
            } catch (IOException e) {
                record.remove("result");
                record.put("state", "failed");
                record.put("error", failure(e));
                history.remove("result");
                history.addProperty("state", "failed");
                verdict = "failed";
                action = failureAction(onFailure);
                continueChain = onFailure.equals("continue");
                SmtpMetrics.incrementEmailScannerFailure();
                log.warn("External scanner {} could not produce a usable result for policy {} ({})",
                        stage.id(), policy.id(), failureType(e));
            }
            record.put("action", policy.observe() ? "none" : action);
            String handling = handling(policy.observe(), verdict, action);
            if (handling != null) {
                record.put("handling", handling);
            }
            envelope.addScanResult(record);
            log.info("External scanner {} policy {} verdict {} action {} mode {}", stage.id(), policy.id(),
                    verdict, record.get("action"), policy.observe() ? "observe" : "enforce");
            previous.add(history);
            if (rank(action) > rank(finalAction)) {
                finalAction = action;
            }
            boolean requiredStagePending = policy.stages().subList(stageIndex + 1, policy.stages().size())
                    .stream().anyMatch(Step::required);
            if (!policy.observe() && (action.equals("reject") || action.equals("defer"))
                    || !continueChain && !requiredStagePending) {
                break;
            }
        }
        return new Outcome(policy.observe() ? "none" : finalAction, List.copyOf(headers));
    }

    private static Map<String, Object> failure(IOException error) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("code", error instanceof ExternalScannerClient.HttpStatusException http
                && http.getStatusCode() == 429 ? "scanner_overloaded"
                : error instanceof ExternalScannerClient.HttpStatusException ? "scanner_http_status" : "scan_failure");
        details.put("type", failureType(error));
        if (error instanceof ExternalScannerClient.HttpStatusException http) {
            details.put("http_status", http.getStatusCode());
        }
        return details;
    }

    private static String handling(boolean observe, String verdict, String action) {
        if (observe) {
            return verdict.equals("failed") || verdict.equals("inconclusive")
                    ? "observe_only_without_verdict" : "observe_only";
        }
        if (verdict.equals("failed")) {
            return action.equals("none") ? "continued_without_verdict"
                    : action.equals("defer") ? "deferred" : "rejected";
        }
        if (verdict.equals("inconclusive")) {
            return action.equals("none") ? "continued_inconclusive"
                    : action.equals("defer") ? "deferred" : "rejected";
        }
        return null;
    }

    private static String failureType(IOException error) {
        return error instanceof ExternalScannerClient.HttpStatusException ? "HttpStatusException"
                : error.getClass().getSimpleName();
    }

    private static ScanRequest request(String id, MessageEnvelope envelope, List<String> recipients,
                                       Connection connection, String direction, Policy policy, Step step,
                                       JsonArray previous, int maximum) throws IOException {
        MessageSource source = envelope.getReceivedMessageSource();
        if (source == null) {
            throw new IOException("No message source available for external scanning");
        }
        JsonObject request = new JsonObject();
        request.addProperty("request_id", id);
        request.addProperty("mode", "inline");

        JsonObject context = new JsonObject();
        context.addProperty("mail_from", trustedText(envelope.getMail() == null ? "" : envelope.getMail(), true));
        for (String recipient : recipients) {
            trustedText(recipient, false);
        }
        context.add("recipients", GSON.toJsonTree(recipients));
        context.addProperty("direction", direction);
        request.add("envelope", context);

        JsonObject peer = new JsonObject();
        var session = connection.getSession();
        String ip = session.getFriendAddr();
        if (ip != null && !ip.isBlank()) {
            if (!InetAddressValidator.getInstance().isValid(ip)) {
                throw new IOException("Invalid external scanner peer IP");
            }
            peer.addProperty("client_ip", ip);
        }
        peer.addProperty("tls", session.isStartTls() || session.isSecurePort());
        if (session.isAuth()) {
            peer.addProperty("authenticated_user", trustedText(session.getUsername(), false));
        }
        request.add("connection", peer);

        JsonObject scope = new JsonObject();
        scope.addProperty("scope", policy.id());
        if (step.profile() != null) {
            scope.addProperty("profile", step.profile());
        }
        request.add("policy", scope);
        request.add("previous_results", step.sharePreviousResults() ? previous.deepCopy() : new JsonArray());

        ScanRequest scan = new ScanRequest(envelope.getMessageId(), source, request);
        // Oversized messages are failures before any bytes are sent, never truncated.
        if (scan.getMessageBytes() > maximum) {
            throw new IOException("External scanner message size limit exceeded");
        }
        return scan;
    }

    private static String trustedText(String value, boolean emptyAllowed) throws IOException {
        if (value == null || value.codePointCount(0, value.length()) > 512 || !emptyAllowed && value.isEmpty()
                || value.matches("(?s).*[\\x00-\\x1f\\x7f].*")) {
            throw new IOException("Invalid external scanner envelope context");
        }
        return value;
    }

    private static String failureAction(String policy) {
        return policy.equals("continue") ? "none" : policy;
    }

    private static int rank(String action) {
        return switch (action) {
            case "reject" -> 3;
            case "defer" -> 2;
            case "tag" -> 1;
            default -> 0;
        };
    }

    private static boolean refuse(Connection connection, String action) throws IOException {
        String uid = connection.getSession().getUID();
        if (action.equals("reject")) {
            SmtpMetrics.incrementEmailScannerRejection();
            connection.write(String.format(SmtpResponses.SCANNER_REJECTED_550, uid));
        } else {
            SmtpMetrics.incrementEmailScannerDeferral();
            connection.write(String.format(SmtpResponses.SCANNER_DEFERRED_451, uid));
        }
        connection.markSmtpResponseSent();
        return false;
    }
}
