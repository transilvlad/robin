package com.mimecast.robin.config.server;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.net.URI;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * External scanner stages and recipient-scoped inline policies.
 *
 * <p>Unlike other server configurations this does not extend {@code ConfigFoundation}: the whole tree is validated
 * strictly once, rejecting unknown fields, wrong types and out-of-range values, so a typo cannot silently weaken
 * scanning.
 *
 * @see com.mimecast.robin.storage.ScannerStorageProcessor
 */
public final class ScannerConfig {
    /**
     * Scanner endpoint.
     *
     * @param id               Stage identifier.
     * @param url              HTTPS base URL; {@code /v1/scan} is appended.
     * @param token            Bearer token.
     * @param timeoutSeconds   Bound for the complete HTTP call.
     * @param maxMessageBytes  Largest original message sent.
     * @param maxResponseBytes Largest response body read.
     * @param caFile           PEM file of the only CAs trusted for this scanner, or {@code null} for the platform's.
     * @param retrySeconds     How long scans fail at once after the scanner stopped answering, or 0 to always wait.
     */
    public record Stage(String id, URI url, String token, int timeoutSeconds,
                        int maxMessageBytes, int maxResponseBytes, Path caFile, int retrySeconds) {
        @Override
        public String toString() {
            return "Scanner stage " + id;
        }
    }

    /**
     * Use of a stage within a policy chain.
     *
     * @param stage                Stage identifier.
     * @param profile              Optional scanner profile.
     * @param sharePreviousResults Whether earlier results in the chain are disclosed to this stage.
     * @param continueOn           Verdicts after which the chain continues.
     * @param onFailure            Optional override for the policy's scanner failure action.
     * @param onInconclusive       Optional override for the policy's inconclusive result action.
     * @param required             Whether this stage must run despite earlier non-terminal findings.
     */
    public record Step(String stage, String profile, boolean sharePreviousResults, Set<String> continueOn,
                       String onFailure, String onInconclusive, boolean required) {
    }

    /**
     * Recipient and direction scoped scanning policy.
     *
     * @param id               Policy identifier, sent as the request scope.
     * @param direction        {@code inbound}, {@code outbound} or {@code both}.
     * @param recipientDomains Lower-case recipient domains, or {@code *}.
     * @param observe          Whether results are recorded without affecting delivery.
     * @param onFailure        {@code continue}, {@code defer} or {@code reject}.
     * @param onInconclusive   {@code continue}, {@code defer} or {@code reject}.
     * @param actions          Recommendation to action overrides.
     * @param allowedHeaders   Lower-case scanner header names that may be applied.
     * @param stages           Ordered stage chain.
     */
    public record Policy(String id, String direction, Set<String> recipientDomains, boolean observe,
                         String onFailure, String onInconclusive, Map<String, String> actions,
                         Set<String> allowedHeaders, List<Step> stages) {
        /**
         * Checks if this policy covers a recipient for a message direction.
         *
         * @param recipient        Envelope recipient.
         * @param messageDirection {@code inbound} or {@code outbound}.
         * @return True if the policy applies.
         */
        public boolean matches(String recipient, String messageDirection) {
            int at = recipient.lastIndexOf('@');
            String domain = at < 0 ? "" : recipient.substring(at + 1).toLowerCase(Locale.ROOT);
            return (direction.equals("both") || direction.equals(messageDirection))
                    && (recipientDomains.contains("*") || recipientDomains.contains(domain));
        }
    }

    private final boolean enabled;
    private final Map<String, Stage> stages;
    private final List<Policy> policies;
    private static final Set<String> VERDICTS = Set.of("no_finding", "suspicious", "malicious");
    private static final Set<String> RECOMMENDATIONS = Set.of("none", "tag", "hold", "quarantine", "defer", "reject");
    private static final Set<String> ACTIONS = Set.of("none", "tag", "defer", "reject");
    private static final int MAX_POLICY_TIMEOUT_SECONDS = 300;

    /**
     * Constructs a new ScannerConfig instance.
     *
     * @param values Configuration map.
     * @throws IllegalArgumentException If any value is unknown, malformed or out of range.
     */
    public ScannerConfig(Map<String, Object> values) {
        JsonObject root = new Gson().toJsonTree(values).getAsJsonObject();
        fields(root, Set.of("enabled", "stages", "policies"));
        enabled = bool(root, "enabled", false);
        stages = new LinkedHashMap<>();
        policies = new ArrayList<>();
        for (JsonElement element : array(root, "stages")) {
            JsonObject stage = object(element);
            fields(stage, Set.of("id", "url", "token", "timeoutSeconds", "maxMessageBytes", "maxResponseBytes",
                    "caFile", "retrySeconds"));
            String id = identifier(text(stage, "id", null));
            URI url;
            try {
                url = URI.create(text(stage, "url", null));
            } catch (IllegalArgumentException e) {
                throw invalid("scanner URL");
            }
            if (!"https".equalsIgnoreCase(url.getScheme()) || url.getHost() == null
                    || url.getRawUserInfo() != null || url.getRawQuery() != null || url.getRawFragment() != null) {
                throw invalid("scanner URL must use HTTPS without credentials, query or fragment");
            }
            String token = text(stage, "token", null);
            if (!token.matches("[A-Za-z0-9._~+/=-]+")) {
                throw invalid("scanner bearer token");
            }
            String caFile = text(stage, "caFile", null, false);
            Path ca;
            try {
                ca = caFile == null ? null : Path.of(caFile);
            } catch (InvalidPathException e) {
                throw invalid("caFile");
            }
            Stage configured = new Stage(id, url, token, integer(stage, "timeoutSeconds", 30, 1, 300),
                    integer(stage, "maxMessageBytes", 10 * 1024 * 1024, 1, 100 * 1024 * 1024),
                    integer(stage, "maxResponseBytes", 64 * 1024, 1, 1024 * 1024), ca,
                    integer(stage, "retrySeconds", 30, 0, 3600));
            if (stages.putIfAbsent(id, configured) != null) {
                throw invalid("duplicate scanner stage");
            }
        }
        Set<String> ids = new HashSet<>();
        for (JsonElement element : array(root, "policies")) {
            JsonObject policy = object(element);
            fields(policy, Set.of("id", "direction", "recipientDomains", "mode", "onFailure", "onInconclusive",
                    "actions", "allowedHeaders", "stages"));
            String id = identifier(text(policy, "id", null));
            if (!ids.add(id)) {
                throw invalid("duplicate scanner policy");
            }
            String direction = choice(text(policy, "direction", "both"), Set.of("inbound", "outbound", "both"));
            Set<String> domains = strings(array(policy, "recipientDomains"));
            if (domains.isEmpty() || domains.stream().anyMatch(domain ->
                    !domain.equals("*") && !domain.matches("[a-z0-9](?:[a-z0-9.-]*[a-z0-9])?"))) {
                throw invalid("recipientDomains must contain lowercase domains or *");
            }
            boolean observe = choice(text(policy, "mode", "enforce"), Set.of("observe", "enforce")).equals("observe");
            String failure = choice(text(policy, "onFailure", "defer"), Set.of("continue", "defer", "reject"));
            String inconclusive = choice(text(policy, "onInconclusive", "defer"), Set.of("continue", "defer", "reject"));
            Map<String, String> actions = new LinkedHashMap<>();
            if (policy.has("actions")) {
                for (var entry : object(policy.get("actions")).entrySet()) {
                    choice(entry.getKey(), RECOMMENDATIONS);
                    actions.put(entry.getKey(), choice(string(entry.getValue()), ACTIONS));
                }
            }
            Set<String> headers = strings(array(policy, "allowedHeaders"));
            if (headers.stream().anyMatch(name -> !name.matches("(?i)X-Scanner-[A-Za-z0-9-]{1,54}"))) {
                throw invalid("allowedHeaders must use the X-Scanner- namespace");
            }
            headers = headers.stream().map(name -> name.toLowerCase(Locale.ROOT))
                    .collect(Collectors.toUnmodifiableSet());
            List<Step> chain = new ArrayList<>();
            Set<String> used = new HashSet<>();
            for (JsonElement stepElement : array(policy, "stages")) {
                JsonObject step = object(stepElement);
                fields(step, Set.of("stage", "profile", "sharePreviousResults", "continueOn",
                        "onFailure", "onInconclusive", "required"));
                String stageId = identifier(text(step, "stage", null));
                if (!stages.containsKey(stageId) || !used.add(stageId)) {
                    throw invalid("unknown or repeated scanner stage");
                }
                String profile = text(step, "profile", null, false);
                if (profile != null) {
                    identifier(profile);
                }
                Set<String> continueOn = step.has("continueOn") ? strings(array(step, "continueOn")) : Set.of("no_finding");
                if (!VERDICTS.containsAll(continueOn)) {
                    throw invalid("continueOn verdict");
                }
                String stepFailure = step.has("onFailure")
                        ? choice(text(step, "onFailure", null), Set.of("continue", "defer", "reject")) : null;
                String stepInconclusive = step.has("onInconclusive")
                        ? choice(text(step, "onInconclusive", null), Set.of("continue", "defer", "reject")) : null;
                chain.add(new Step(stageId, profile, bool(step, "sharePreviousResults", false), continueOn,
                        stepFailure, stepInconclusive, bool(step, "required", false)));
            }
            if (chain.isEmpty() || chain.size() > 32) {
                throw invalid("policy must contain 1 to 32 scanner stages");
            }
            // The whole chain runs while the sender waits for the DATA reply (RFC 5321 suggests 10 minutes).
            if (chain.stream().mapToInt(step -> stages.get(step.stage()).timeoutSeconds()).sum()
                    > MAX_POLICY_TIMEOUT_SECONDS) {
                throw invalid("policy stage timeouts must total at most " + MAX_POLICY_TIMEOUT_SECONDS + " seconds");
            }
            policies.add(new Policy(id, direction, domains, observe, failure, inconclusive,
                    Map.copyOf(actions), headers, List.copyOf(chain)));
        }
        if (enabled && (stages.isEmpty() || policies.isEmpty())) {
            throw invalid("enabled scanners need stages and policies");
        }
    }

    /**
     * Checks if external scanning is enabled.
     *
     * @return true if enabled, false otherwise.
     */
    public boolean isEnabled() {
        return enabled;
    }

    /**
     * Gets a configured stage.
     *
     * @param id Stage identifier.
     * @return Stage, or null if not configured.
     */
    public Stage getStage(String id) {
        return stages.get(id);
    }

    /**
     * Gets the stages that a policy uses.
     *
     * @return Stages, each once.
     */
    public List<Stage> getUsedStages() {
        return stages.values().stream().filter(stage -> policies.stream()
                .anyMatch(policy -> policy.stages().stream().anyMatch(step -> step.stage().equals(stage.id())))).toList();
    }

    /**
     * Gets the first policy matching a recipient and direction.
     *
     * @param recipient Envelope recipient.
     * @param direction {@code inbound} or {@code outbound}.
     * @return Policy, or null if the recipient is not scanned.
     */
    public Policy getPolicy(String recipient, String direction) {
        return policies.stream().filter(policy -> policy.matches(recipient, direction)).findFirst().orElse(null);
    }

    private static IllegalArgumentException invalid(String field) {
        return new IllegalArgumentException("Invalid external scanner configuration: " + field);
    }

    private static JsonObject object(JsonElement value) {
        if (value == null || !value.isJsonObject()) {
            throw invalid("expected object");
        }
        return value.getAsJsonObject();
    }

    private static void fields(JsonObject value, Set<String> allowed) {
        if (!allowed.containsAll(value.keySet())) {
            throw invalid("unknown field");
        }
    }

    private static JsonArray array(JsonObject object, String name) {
        if (!object.has(name)) {
            return new JsonArray();
        }
        if (!object.get(name).isJsonArray()) {
            throw invalid(name);
        }
        return object.getAsJsonArray(name);
    }

    private static String string(JsonElement value) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw invalid("expected string");
        }
        return value.getAsString();
    }

    private static String text(JsonObject object, String name, String fallback) {
        return text(object, name, fallback, true);
    }

    private static String text(JsonObject object, String name, String fallback, boolean required) {
        String value = object.has(name) ? string(object.get(name)) : fallback;
        if (value == null && !required) {
            return null;
        }
        if (value == null || value.isBlank() || value.length() > 4096 || value.matches("(?s).*[\\x00-\\x1f\\x7f].*")) {
            throw invalid(name);
        }
        return value;
    }

    private static String identifier(String value) {
        if (!value.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")) {
            throw invalid("identifier");
        }
        return value;
    }

    private static String choice(String value, Set<String> allowed) {
        if (!allowed.contains(value)) {
            throw invalid("unsupported option");
        }
        return value;
    }

    private static Set<String> strings(JsonArray values) {
        Set<String> result = new HashSet<>();
        for (JsonElement value : values) {
            if (!result.add(string(value))) {
                throw invalid("duplicate list entry");
            }
        }
        return Set.copyOf(result);
    }

    private static boolean bool(JsonObject object, String name, boolean fallback) {
        if (!object.has(name)) {
            return fallback;
        }
        JsonElement value = object.get(name);
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
            throw invalid(name);
        }
        return value.getAsBoolean();
    }

    private static int integer(JsonObject object, String name, int fallback, int minimum, int maximum) {
        if (!object.has(name)) {
            return fallback;
        }
        JsonElement value = object.get(name);
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw invalid(name);
        }
        try {
            int number = value.getAsBigDecimal().intValueExact();
            if (number < minimum || number > maximum) {
                throw invalid(name);
            }
            return number;
        } catch (ArithmeticException e) {
            throw invalid(name);
        }
    }
}
