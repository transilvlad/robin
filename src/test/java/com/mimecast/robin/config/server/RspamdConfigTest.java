package com.mimecast.robin.config.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for RspamdConfig.
 */
class RspamdConfigTest {

    @Test
    void testDefaultValues() {
        RspamdConfig config = new RspamdConfig(new HashMap<>());

        assertFalse(config.isEnabled(), "Default enabled should be false");
        assertEquals("localhost", config.getHost(), "Default host should be localhost");
        assertEquals(11333, config.getPort(), "Default port should be 11333");
        assertEquals(30, config.getTimeout(), "Default timeout should be 30");
        assertTrue(config.isSpfScanEnabled(), "Default SPF scan should be enabled");
        assertTrue(config.isDkimScanEnabled(), "Default DKIM scan should be enabled");
        assertTrue(config.isDmarcScanEnabled(), "Default DMARC scan should be enabled");
        assertEquals(7.0, config.getRejectThreshold(), "Default reject threshold should be 7.0");
        assertEquals(15.0, config.getDiscardThreshold(), "Default discard threshold should be 15.0");
        assertTrue(config.isDiscardEnabled());
    }

    @Test
    void testCustomValues() {
        Map<String, Object> map = new HashMap<>();
        map.put("enabled", true);
        map.put("host", "rspamd.example.com");
        map.put("port", 9999);
        map.put("timeout", 60);
        map.put("spfScanEnabled", false);
        map.put("dkimScanEnabled", false);
        map.put("dmarcScanEnabled", false);
        map.put("rejectThreshold", 10.0);
        map.put("discardThreshold", 20.0);
        map.put("discardEnabled", false);

        RspamdConfig config = new RspamdConfig(map);

        assertTrue(config.isEnabled(), "Enabled should be true");
        assertEquals("rspamd.example.com", config.getHost(), "Host should be rspamd.example.com");
        assertEquals(9999, config.getPort(), "Port should be 9999");
        assertEquals(60, config.getTimeout(), "Timeout should be 60");
        assertFalse(config.isSpfScanEnabled(), "SPF scan should be disabled");
        assertFalse(config.isDkimScanEnabled(), "DKIM scan should be disabled");
        assertFalse(config.isDmarcScanEnabled(), "DMARC scan should be disabled");
        assertEquals(10.0, config.getRejectThreshold(), "Reject threshold should be 10.0");
        assertEquals(20.0, config.getDiscardThreshold(), "Discard threshold should be 20.0");
        assertFalse(config.isDiscardEnabled());
    }

    @Test
    void testPartialConfiguration() {
        Map<String, Object> map = new HashMap<>();
        map.put("enabled", true);
        map.put("host", "custom-host");
        // Other values should use defaults

        RspamdConfig config = new RspamdConfig(map);

        assertTrue(config.isEnabled(), "Enabled should be true");
        assertEquals("custom-host", config.getHost(), "Host should be custom-host");
        assertEquals(11333, config.getPort(), "Port should use default");
        assertEquals(30, config.getTimeout(), "Timeout should use default");
        assertTrue(config.isSpfScanEnabled(), "SPF scan should use default");
        assertTrue(config.isDkimScanEnabled(), "DKIM scan should use default");
        assertTrue(config.isDmarcScanEnabled(), "DMARC scan should use default");
    }

    @Test
    void testEmailAuthenticationFlags() {
        // Test all enabled (default)
        Map<String, Object> map1 = new HashMap<>();
        RspamdConfig config1 = new RspamdConfig(map1);
        assertTrue(config1.isSpfScanEnabled());
        assertTrue(config1.isDkimScanEnabled());
        assertTrue(config1.isDmarcScanEnabled());

        // Test all disabled
        Map<String, Object> map2 = new HashMap<>();
        map2.put("spfScanEnabled", false);
        map2.put("dkimScanEnabled", false);
        map2.put("dmarcScanEnabled", false);
        RspamdConfig config2 = new RspamdConfig(map2);
        assertFalse(config2.isSpfScanEnabled());
        assertFalse(config2.isDkimScanEnabled());
        assertFalse(config2.isDmarcScanEnabled());

        // Test mixed configuration
        Map<String, Object> map3 = new HashMap<>();
        map3.put("spfScanEnabled", true);
        map3.put("dkimScanEnabled", false);
        map3.put("dmarcScanEnabled", true);
        RspamdConfig config3 = new RspamdConfig(map3);
        assertTrue(config3.isSpfScanEnabled());
        assertFalse(config3.isDkimScanEnabled());
        assertTrue(config3.isDmarcScanEnabled());
    }

    @Test
    void testThresholds() {
        Map<String, Object> map = new HashMap<>();
        map.put("rejectThreshold", 5.5);
        map.put("discardThreshold", 12.75);

        RspamdConfig config = new RspamdConfig(map);

        assertEquals(5.5, config.getRejectThreshold(), 0.001, "Reject threshold should be 5.5");
        assertEquals(12.75, config.getDiscardThreshold(), 0.001, "Discard threshold should be 12.75");
    }

    @Test
    void testEmptyMap() {
        RspamdConfig config = new RspamdConfig(new HashMap<>());
        assertNotNull(config, "Config should not be null");
        assertTrue(config.isEmpty(), "Config map should be empty");
    }

    @Test
    void testNullSafety() {
        Map<String, Object> map = new HashMap<>();
        map.put("enabled", null);
        map.put("host", null);

        RspamdConfig config = new RspamdConfig(map);

        // Should use defaults when values are null
        assertFalse(config.isEnabled());
        assertNull(config.getHost()); // String property returns null when value is null
    }

    @Test
    void testGetDkimSigningDefaultsWhenAbsent() {
        RspamdConfig config = new RspamdConfig(new HashMap<>());
        RspamdConfig.DkimSigningConfig signing = config.getDkimSigning();

        assertNotNull(signing, "DkimSigningConfig should not be null");
        assertFalse(signing.isEnabled(), "Default DKIM signing should be disabled");
        assertEquals("", signing.getJdbcUrl(), "Default jdbcUrl should be empty");
        assertEquals("", signing.getUser(), "Default user should be empty");
        assertEquals("", signing.getPassword(), "Default password should be empty");
        assertEquals("", signing.getSigningQuery(), "Default signingQuery should be empty");
    }

    @Test
    void testGetDkimSigningWithValues() {
        Map<String, Object> dkimMap = new HashMap<>();
        dkimMap.put("enabled", true);
        dkimMap.put("jdbcUrl", "jdbc:postgresql://db:5432/robin");
        dkimMap.put("user", "robin");
        dkimMap.put("password", "secret");
        dkimMap.put("signingQuery", "SELECT domain, selector FROM dkim WHERE domain = ?");
        dkimMap.put("keyPath", "/var/lib/rspamd/dkim/$domain.$selector.key");

        Map<String, Object> map = new HashMap<>();
        map.put("dkimSigning", dkimMap);

        RspamdConfig config = new RspamdConfig(map);
        RspamdConfig.DkimSigningConfig signing = config.getDkimSigning();

        assertTrue(signing.isEnabled(), "DKIM signing should be enabled");
        assertEquals("jdbc:postgresql://db:5432/robin", signing.getJdbcUrl());
        assertEquals("robin", signing.getUser());
        assertEquals("secret", signing.getPassword());
        assertEquals("SELECT domain, selector FROM dkim WHERE domain = ?", signing.getSigningQuery());
        assertEquals("/var/lib/rspamd/dkim/$domain.$selector.key", signing.getKeyPath());
    }

    @Test
    void testGetDkimSigningKeyPathDefault() {
        RspamdConfig config = new RspamdConfig(new HashMap<>());
        assertEquals("/usr/local/robin/cfg/dkim/$domain.$selector.key", config.getDkimSigning().getKeyPath(),
                "Default keyPath is in Robin's configuration directory");
        assertEquals("", new RspamdConfig(Map.of("dkimSigning", Map.of("keyPath", ""))).getDkimSigning().getKeyPath());
        // An emptied keyPath no longer turns signing off: enabled, it stops startup instead of sending unsigned.
        IllegalArgumentException empty = assertThrows(IllegalArgumentException.class, () -> new RspamdConfig(
                Map.of("dkimSigning", Map.of("enabled", true, "jdbcUrl", "jdbc:postgresql://db/robin", "keyPath", " ")))
                .getDkimSigning().validate());
        assertEquals("keyPath must be set", empty.getMessage());
        // Nor does it sign without a database to look selectors up in, which would defer every message.
        IllegalArgumentException noLookup = assertThrows(IllegalArgumentException.class, () -> new RspamdConfig(
                Map.of("dkimSigning", Map.of("enabled", true))).getDkimSigning().validate());
        assertEquals("jdbcUrl must be set", noLookup.getMessage());
        new RspamdConfig(Map.of("dkimSigning", Map.of("enabled", true, "jdbcUrl", "jdbc:postgresql://db/robin")))
                .getDkimSigning().validate();
        new RspamdConfig(Map.of("dkimSigning", Map.of("keyPath", ""))).getDkimSigning().validate();
    }

    @Test
    void dkimSigningPoolSizeFollowsTheConfigurationWithinItsBounds() {
        assertEquals(4, new RspamdConfig(new HashMap<>()).getDkimSigning().getMaxPoolSize());
        assertEquals(2, new RspamdConfig(Map.of("dkimSigning", Map.of("maxPoolSize", 2)))
                .getDkimSigning().getMaxPoolSize());
        assertThrows(IllegalArgumentException.class, () -> new RspamdConfig(Map.of("dkimSigning",
                Map.of("maxPoolSize", 0))).getDkimSigning().getMaxPoolSize());
        assertThrows(IllegalArgumentException.class, () -> new RspamdConfig(Map.of("dkimSigning",
                Map.of("maxPoolSize", 17))).getDkimSigning().getMaxPoolSize());
        new RspamdConfig(Map.of("dkimSigning", Map.of("maxPoolSize", 0))).getDkimSigning().validate();
        assertThrows(IllegalArgumentException.class, () -> new RspamdConfig(Map.of("dkimSigning",
                Map.of("enabled", true, "maxPoolSize", 0))).getDkimSigning().validate());
    }

    @Test
    void dkimSigningTimeoutsOutOfBoundsFailValidation() {
        new RspamdConfig(Map.of("dkimSigning", Map.of("enabled", true, "jdbcUrl", "jdbc:postgresql://db/robin")))
                .getDkimSigning().validate();
        for (Map<String, Object> timeouts : List.<Map<String, Object>>of(Map.of("connectionTimeoutMillis", 0),
                Map.of("connectionTimeoutMillis", 60001), Map.of("socketTimeoutSeconds", -1),
                Map.of("socketTimeoutSeconds", 601))) {
            Map<String, Object> signing = new HashMap<>(timeouts);
            signing.put("enabled", true);
            signing.put("jdbcUrl", "jdbc:postgresql://db/robin");
            assertThrows(IllegalArgumentException.class,
                    () -> new RspamdConfig(Map.of("dkimSigning", signing)).getDkimSigning().validate(),
                    timeouts.toString());
        }
    }

    @Test
    void dkimSigningKeysComeFromFilesUnlessRobinAdminIsChosen() {
        RspamdConfig.DkimSigningConfig defaults = new RspamdConfig(new HashMap<>()).getDkimSigning();
        assertEquals("file", defaults.getKeySource());
        assertEquals(5000, defaults.getRobinAdmin().getTimeoutMillis());
        assertEquals(60, defaults.getRobinAdmin().getCacheSeconds());
        assertEquals(86400, defaults.getRobinAdmin().getStaleSeconds());
        assertEquals("", defaults.getRobinAdmin().getUrl());

        assertEquals("robin-admin", new RspamdConfig(Map.of("dkimSigning", Map.of("keySource", "robin-admin")))
                .getDkimSigning().getKeySource());
        assertThrows(IllegalArgumentException.class, () -> new RspamdConfig(Map.of("dkimSigning",
                Map.of("enabled", true, "keySource", "vault"))).getDkimSigning().validate());
    }

    @Test
    void aRobinAdminKeySourceIsValidatedWhenSigningIsEnabled(@TempDir Path directory) throws Exception {
        Path apiKey = Files.writeString(directory.resolve("robin_admin_dkim_api_key"), "secret\n");
        Map<String, Object> valid = Map.of("url", "https://admin.example.com:3443/robin-admin",
                "apiKeyFile", apiKey.toString(), "timeoutMillis", 250, "cacheSeconds", 0, "staleSeconds", 0);
        robinAdmin(valid).validate();
        robinAdmin(merge(valid, Map.of("url", "http://admin-backend:3001", "timeoutMillis", 60000,
                "cacheSeconds", 3600, "staleSeconds", 604800))).validate();

        Path empty = Files.writeString(directory.resolve("empty"), " \n");
        for (Map<String, Object> invalid : List.<Map<String, Object>>of(
                Map.of("url", ""), Map.of("url", "ftp://admin.example.com"), Map.of("url", "admin-backend:3001"),
                Map.of("url", "http://admin.example.com/?x=1"), Map.of("url", "http://admin.example.com/#x"),
                Map.of("url", "http://admin example.com"),
                Map.of("apiKeyFile", ""), Map.of("apiKeyFile", directory.resolve("missing").toString()),
                Map.of("apiKeyFile", directory.toString()), Map.of("apiKeyFile", empty.toString()),
                Map.of("timeoutMillis", 249), Map.of("timeoutMillis", 60001),
                Map.of("cacheSeconds", -1), Map.of("cacheSeconds", 3601),
                Map.of("staleSeconds", -1), Map.of("staleSeconds", 604801))) {
            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                    () -> robinAdmin(merge(valid, invalid)).validate(), invalid.toString());
            assertTrue(refused.getMessage().startsWith("robinAdmin."), refused.getMessage());
        }

        // Checked only when it is used.
        new RspamdConfig(Map.of("dkimSigning", Map.of("enabled", true, "jdbcUrl", "jdbc:postgresql://db/robin",
                "robinAdmin", Map.of("url", "ftp://x")))).getDkimSigning().validate();
        new RspamdConfig(Map.of("dkimSigning", Map.of("keySource", "robin-admin"))).getDkimSigning().validate();
    }

    private static RspamdConfig.DkimSigningConfig robinAdmin(Map<String, Object> settings) {
        return new RspamdConfig(Map.of("dkimSigning", Map.of("enabled", true, "keySource", "robin-admin",
                "robinAdmin", settings))).getDkimSigning();
    }

    private static Map<String, Object> merge(Map<String, Object> base, Map<String, Object> override) {
        Map<String, Object> merged = new HashMap<>(base);
        merged.putAll(override);
        return merged;
    }

    @Test
    void testGetDkimSigningBackendDefaultIsRspamd() {
        RspamdConfig config = new RspamdConfig(new HashMap<>());
        assertEquals("rspamd", config.getDkimSigning().getBackend(), "Default backend should be rspamd");
    }

    @Test
    void testGetDkimSigningBackendCustomValue() {
        Map<String, Object> dkimMap = new HashMap<>();
        dkimMap.put("backend", "native");
        Map<String, Object> map = new HashMap<>();
        map.put("dkimSigning", dkimMap);

        RspamdConfig config = new RspamdConfig(map);
        assertEquals("native", config.getDkimSigning().getBackend(), "Backend should be native");
    }
}
