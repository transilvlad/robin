package com.mimecast.robin.config.server;

import com.google.gson.Gson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ScannerConfigTest {
    @ParameterizedTest
    @ValueSource(strings = {"http://scanner.example", "https://user:password@scanner.example",
            "https://scanner.example?token=secret", "https://scanner.example#fragment", "https:///scan"})
    void refusesUnsafeScannerUrls(String url) {
        assertThrows(IllegalArgumentException.class, () -> new ScannerConfig(Map.of("stages",
                List.of(Map.of("id", "first", "url", url, "token", "synthetic-token")))));
    }

    @Test
    void validatesPolicyFields() {
        for (Map<String, Object> override : List.of(
                Map.<String, Object>of("allowedHeaders", List.of("Authentication-Results")),
                Map.<String, Object>of("actions", Map.of("reject", "discard")),
                Map.<String, Object>of("stages", List.of(Map.of("stage", "missing"))),
                Map.<String, Object>of("stages", List.of(Map.of("stage", "first"), Map.of("stage", "first"))),
                Map.<String, Object>of("stages", List.of(Map.of("stage", "first", "onFailure", "ignore"))),
                Map.<String, Object>of("stages", List.of(Map.of("stage", "first", "onInconclusive", "ignore"))),
                Map.<String, Object>of("recipientDomains", List.of("Example.org")),
                Map.<String, Object>of("mode", "async"),
                Map.<String, Object>of("unknown", true))) {
            Map<String, Object> policy = new HashMap<>(policy("default", "both", "*"));
            policy.putAll(override);
            assertThrows(IllegalArgumentException.class, () -> new ScannerConfig(Map.of(
                    "enabled", true, "stages", List.of(stage()), "policies", List.of(policy))));
        }
        for (Object timeout : List.of(0, 301, 1.5, "30")) {
            Map<String, Object> stage = new HashMap<>(stage());
            stage.put("timeoutSeconds", timeout);
            assertThrows(IllegalArgumentException.class, () -> new ScannerConfig(Map.of("stages", List.of(stage))));
        }
        assertThrows(IllegalArgumentException.class, () -> new ScannerConfig(Map.of("enabled", true)));
    }

    @Test
    void stageCaFileIsOptional() {
        assertNull(new ScannerConfig(Map.of("stages", List.of(stage()))).getStage("first").caFile());
        Map<String, Object> stage = new HashMap<>(stage());
        stage.put("caFile", "/run/secrets/scanner_ca");
        assertEquals(Path.of("/run/secrets/scanner_ca"),
                new ScannerConfig(Map.of("stages", List.of(stage))).getStage("first").caFile());
        for (Object caFile : List.of("", 1)) {
            stage.put("caFile", caFile);
            assertThrows(IllegalArgumentException.class, () -> new ScannerConfig(Map.of("stages", List.of(stage))));
        }
    }

    @Test
    void stageRetrySecondsDefaultToThirtyAndCanBeZero() {
        assertEquals(30, new ScannerConfig(Map.of("stages", List.of(stage()))).getStage("first").retrySeconds());
        Map<String, Object> stage = new HashMap<>(stage());
        stage.put("retrySeconds", 0);
        assertEquals(0, new ScannerConfig(Map.of("stages", List.of(stage))).getStage("first").retrySeconds());
        for (Object invalid : List.of(-1, 3601, "30")) {
            stage.put("retrySeconds", invalid);
            assertThrows(IllegalArgumentException.class, () -> new ScannerConfig(Map.of("stages", List.of(stage))));
        }
    }

    @Test
    void warnsOfMessagesTooLargeToScan() {
        Map<String, Object> scanners = Map.of("enabled", true, "stages", List.of(stage()),
                "policies", List.of(policy("default", "both", "*")));

        List<String> warnings = new ServerConfig(new HashMap<>(Map.of("scanners", scanners,
                "smtpPort", 25L, "securePort", 0L, "submissionPort", 587L,
                "smtpConfig", Map.of("emailSizeLimit", 20971520L),
                "secureConfig", Map.of("emailSizeLimit", 20971520L),
                "submissionConfig", Map.of("emailSizeLimit", 10485760L)))).scannerSizeWarnings();

        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().startsWith("smtpConfig.emailSizeLimit is 20971520 bytes, but scanner stage first"
                + " is sent at most 10485760 bytes (maxMessageBytes)"), warnings.getFirst());
    }

    @Test
    void capsPolicyChainTimeout() {
        List<Map<String, Object>> stages = List.of(
                Map.of("id", "first", "url", "https://first.example", "token", "synthetic", "timeoutSeconds", 200),
                Map.of("id", "second", "url", "https://second.example", "token", "synthetic", "timeoutSeconds", 100),
                Map.of("id", "third", "url", "https://third.example", "token", "synthetic", "timeoutSeconds", 1));
        Map<String, Object> fits = Map.of("id", "fits", "recipientDomains", List.of("*"),
                "stages", List.of(Map.of("stage", "first"), Map.of("stage", "second")));
        Map<String, Object> exceeds = Map.of("id", "exceeds", "recipientDomains", List.of("*"),
                "stages", List.of(Map.of("stage", "first"), Map.of("stage", "second"), Map.of("stage", "third")));
        assertTrue(new ScannerConfig(Map.of("enabled", true, "stages", stages, "policies", List.of(fits))).isEnabled());
        assertThrows(IllegalArgumentException.class, () -> new ScannerConfig(Map.of(
                "enabled", true, "stages", stages, "policies", List.of(exceeds))));
    }

    @Test
    void firstMatchingPolicyWins() {
        ScannerConfig config = new ScannerConfig(Map.of("enabled", true, "stages", List.of(stage()), "policies",
                List.of(policy("specific", "inbound", "example.org"), policy("fallback", "both", "*"))));
        assertEquals("specific", config.getPolicy("alice@EXAMPLE.ORG", "inbound").id());
        assertEquals("fallback", config.getPolicy("alice@example.org", "outbound").id());
        assertEquals("fallback", config.getPolicy("alice@elsewhere.org", "inbound").id());
        assertFalse(config.getStage("first").toString().contains("synthetic-token"));
    }

    @Test
    void stageFailureActionsAreOptionalAndCanOverridePolicyDefaults() {
        ScannerConfig config = new ScannerConfig(Map.of("enabled", true, "stages", List.of(stage()), "policies",
                List.of(Map.of("id", "default", "recipientDomains", List.of("*"), "onFailure", "defer",
                        "onInconclusive", "reject", "stages", List.of(Map.of("stage", "first",
                                "onFailure", "continue", "onInconclusive", "defer"))))));

        ScannerConfig.Step step = config.getPolicy("alice@example.org", "inbound").stages().getFirst();
        assertEquals("continue", step.onFailure());
        assertEquals("defer", step.onInconclusive());

        ScannerConfig inherited = new ScannerConfig(Map.of("enabled", true, "stages", List.of(stage()),
                "policies", List.of(policy("default", "both", "*"))));
        assertNull(inherited.getPolicy("alice@example.org", "inbound").stages().getFirst().onFailure());
        assertNull(inherited.getPolicy("alice@example.org", "inbound").stages().getFirst().onInconclusive());
    }

    @Test
    void requiredStageIsRecordedInPolicy() {
        ScannerConfig config = new ScannerConfig(Map.of("enabled", true, "stages", List.of(stage()), "policies",
                List.of(Map.of("id", "default", "recipientDomains", List.of("*"),
                        "stages", List.of(Map.of("stage", "first", "required", true))))));

        assertTrue(config.getPolicy("alice@example.org", "inbound").stages().getFirst().required());
    }

    @Test
    void inlineConfigOverridesFile(@TempDir Path dir)
            throws Exception {
        Files.writeString(dir.resolve("server.json5"), "{}");
        Files.writeString(dir.resolve("scanners.json5"), new Gson().toJson(Map.of(
                "enabled", true, "stages", List.of(stage()), "policies", List.of(policy("default", "both", "*")))));
        ServerConfig external = new ServerConfig(dir.resolve("server.json5").toString());
        assertTrue(external.getScanners().isEnabled());
        assertSame(external.getScanners(), external.getScanners());
        external.getMap().put("scanners", Map.of("enabled", false));
        assertFalse(external.getScanners().isEnabled());
        Files.writeString(dir.resolve("server.json5"), "{\"scanners\":{\"enabled\":false}}");
        assertFalse(new ServerConfig(dir.resolve("server.json5").toString()).getScanners().isEnabled());
    }

    private Map<String, Object> stage() {
        return Map.of("id", "first", "url", "https://scanner.example", "token", "synthetic-token");
    }

    private Map<String, Object> policy(String id, String direction, String domain) {
        return Map.of("id", id, "direction", direction, "recipientDomains", List.of(domain),
                "stages", List.of(Map.of("stage", "first")));
    }
}
