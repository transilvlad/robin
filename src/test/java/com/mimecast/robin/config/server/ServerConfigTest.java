package com.mimecast.robin.config.server;

import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Foundation;
import com.mimecast.robin.config.StalwartConfig;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.naming.ConfigurationException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

class ServerConfigTest {

    @BeforeAll
    static void before() throws ConfigurationException {
        Foundation.init("src/test/resources/cfg/");
    }

    @Test
    void getBind() {
        assertEquals("::", Config.getServer().getBind());
    }

    @Test
    void getSmtpPort() {
        assertEquals(25, Config.getServer().getSmtpPort());
    }

    @Test
    void smtpSessionsGetTenSecondsToFinishAtShutdownByDefault() {
        assertEquals(10, new ServerConfig(new HashMap<>()).getSmtpShutdownGraceSeconds());
        assertEquals(0, new ServerConfig(new HashMap<>(Map.of("smtpShutdownGraceSeconds", -5L)))
                .getSmtpShutdownGraceSeconds());
    }

    @Test
    void queueDeliveriesRunAnHourAtMostByDefaultAndTheLimitMustBeAboveZero() {
        assertEquals(3600, new ServerConfig(new HashMap<>(Map.of("queue", new HashMap<>()))).getQueueMaxDeliverySeconds());
        for (long seconds : new long[]{0, -1}) {
            ServerConfig config = new ServerConfig(new HashMap<>(Map.of("queue",
                    new HashMap<>(Map.of("maxDeliverySeconds", seconds)))));
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class, config::validate,
                    "A limit of " + seconds + " fails at load, not every delivery");
            assertTrue(error.getMessage().endsWith(" queue: maxDeliverySeconds must be above 0: " + seconds),
                    error.getMessage());
        }
    }

    @Test
    void attachmentScansTakeTwoMinutesAtMostByDefaultAndTheLimitMustBeAboveZero() {
        assertEquals(120, new ServerConfig(new HashMap<>(Map.of("clamav", new HashMap<>()))).getClamAVScanAttachmentsTimeout());
        for (long seconds : new long[]{0, -1}) {
            ServerConfig config = new ServerConfig(new HashMap<>(Map.of("clamav",
                    new HashMap<>(Map.of("scanAttachmentsTimeout", seconds)))));
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class, config::validate,
                    "A limit of " + seconds + " fails at load, not every message with an attachment");
            assertTrue(error.getMessage().endsWith(" clamav: scanAttachmentsTimeout must be above 0: " + seconds),
                    error.getMessage());
        }
    }

    @Test
    void ipv6ClientsAreCountedPerAddressByDefaultAndThePrefixLengthMustBeOneIPv6Has() {
        assertEquals(128, new ServerConfig(new HashMap<>()).getIpv6PrefixLength());
        assertEquals(64, new ServerConfig(new HashMap<>(Map.of("ipv6PrefixLength", 64L))).getIpv6PrefixLength());
        for (long length : new long[]{0, -1, 129}) {
            ServerConfig config = new ServerConfig(new HashMap<>(Map.of("ipv6PrefixLength", length)));
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class, config::validate,
                    "A prefix length of " + length + " fails at load, not every IPv6 connection");
            assertTrue(error.getMessage().endsWith(": ipv6PrefixLength must be between 1 and 128"), error.getMessage());
        }
        assertThrows(IllegalArgumentException.class,
                new ServerConfig(new HashMap<>(Map.of("ipv6PrefixLength", "half")))::validate);
    }

    @Test
    void anInboundRelayWithTlsCannotGreetWithHelo() {
        ServerConfig config = relay(true, "SMTP", true);
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, config::validate,
                "Fails at load, or every message would wait in the queue until it expires");
        assertTrue(error.getMessage().contains(" relay: tls: true needs protocol: \"esmtp\""), error.getMessage());

        for (ServerConfig valid : List.of(relay(true, "ESMTP", true), relay(true, "smtp", false),
                // The host and its protocol are only used for incoming mail.
                relay(false, "smtp", true))) {
            assertDoesNotThrow(valid::validate, valid.getMap().toString());
        }
    }

    private static ServerConfig relay(boolean inbound, String protocol, boolean tls) {
        return new ServerConfig(new HashMap<>(Map.of("relay", new HashMap<>(Map.of(
                "inboundEnabled", inbound, "protocol", protocol, "tls", tls)))));
    }

    @Test
    void isAuth() {
        assertTrue(Config.getServer().isAuth());
    }

    @Test
    void isStartTls() {
        assertTrue(Config.getServer().isStartTls());
    }

    @Test
    void isChunking() {
        assertTrue(Config.getServer().isChunking());
    }

    @Test
    void getKeyStore() {
        assertEquals("src/test/resources/keystore.jks", Config.getServer().getKeyStore());
    }

    @Test
    void getKeyStorePassword() {
        assertEquals("avengers", Config.getServer().getKeyStorePassword());
    }

    @Test
    void getUsers() {
        assertEquals(3, Config.getServer().getUsers().getList().size());
    }

    @Test
    void getUser() {
        // Tested in UserConfigTest.
        assertTrue(Config.getServer().getUsers().getUser("tony@example.com").isPresent());
    }

    @Test
    void getScenarios() {
        // Tested in ScenarioConfigTest.
        assertFalse(Config.getServer().getScenarios().isEmpty());
    }

    @Test
    void getBlocklistConfig() {
        BlocklistConfig blocklistConfig = Config.getServer().getBlocklistConfig();
        assertNotNull(blocklistConfig, "Blocklist config should not be null");
        assertTrue(blocklistConfig.isEnabled(), "Blocklist should be enabled in test config");
        assertEquals(3, blocklistConfig.getEntries().size(), "Should have 3 blocklist entries");
        assertTrue(blocklistConfig.getEntries().contains("192.168.100.100"), "Should contain test IP");
        assertTrue(blocklistConfig.getEntries().contains("10.0.0.0/8"), "Should contain test CIDR");
    }

    @Test
    void isXclientEnabled() {
        // Test config has xclientEnabled set to true for testing
        assertTrue(Config.getServer().isXclientEnabled(), "XCLIENT should be enabled in test config");
    }

    @Test
    void isRenameHeaderEnabled() {
        // Test config has renameHeaderEnabled set to true for testing
        assertTrue(Config.getServer().isRenameHeaderEnabled(), "Rename header should be enabled in test config");
    }

    @Test
    void isRenameHeaderEnabledDefaultsFalse() {
        assertFalse(new ServerConfig(new java.util.HashMap<>()).isRenameHeaderEnabled());
    }

    @Test
    void getIpv6PrefixLength() {
        assertEquals(128, Config.getServer().getIpv6PrefixLength());
        assertEquals(128, new ServerConfig(new java.util.HashMap<>()).getIpv6PrefixLength());
        assertEquals(48, new ServerConfig(new java.util.HashMap<>(java.util.Map.of("ipv6PrefixLength", 48L)))
                .getIpv6PrefixLength());
    }

    
    @Test
    void emptyExternalConfigFileFallsBackToEmptyMap() throws Exception {
        Path configDir = Files.createTempDirectory("server-config-empty-external-");
        Files.writeString(configDir.resolve("server.json5"), "{ hostname: \"example.com\" }\n");
        Files.writeString(configDir.resolve("stalwart.json5"), "");

        ServerConfig serverConfig = new ServerConfig(configDir.resolve("server.json5").toString());

        assertFalse(serverConfig.getStalwart().isEnabled());
        assertNotNull(serverConfig.getStalwart().getMap());
        assertTrue(serverConfig.getStalwart().getMap().isEmpty());
    }

    @Test
    void missingExternalConfigIsCachedUntilReloaded() throws Exception {
        Path configDir = Files.createTempDirectory("server-config-missing-external-");
        Files.writeString(configDir.resolve("server.json5"), "{ hostname: \"example.com\" }\n");

        ServerConfig serverConfig = new ServerConfig(configDir.resolve("server.json5").toString());

        StalwartConfig initial = serverConfig.getStalwart();
        assertFalse(initial.isEnabled());

        ExecutorService executor = Executors.newFixedThreadPool(4);
        try {
            List<Callable<StalwartConfig>> tasks = List.of(
                    serverConfig::getStalwart,
                    serverConfig::getStalwart,
                    serverConfig::getStalwart,
                    serverConfig::getStalwart
            );
            for (var future : executor.invokeAll(tasks)) {
                assertFalse(future.get().isEnabled());
            }
        } finally {
            executor.shutdownNow();
        }

        Files.writeString(configDir.resolve("stalwart.json5"), "{ enabled: true, baseUrl: \"http://127.0.0.1:8081\" }\n");

        assertFalse(serverConfig.getStalwart().isEnabled());

        ServerConfig reloaded = new ServerConfig(configDir.resolve("server.json5").toString());
        assertTrue(reloaded.getStalwart().isEnabled());
        assertEquals("http://127.0.0.1:8081", reloaded.getStalwart().getBaseUrl());
    }
}
