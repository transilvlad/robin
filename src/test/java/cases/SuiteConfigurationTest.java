package cases;

import com.mimecast.robin.config.BasicConfig;
import com.mimecast.robin.config.server.ListenerConfig;
import com.mimecast.robin.config.server.RspamdConfig;
import com.mimecast.robin.config.server.ServerConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class SuiteConfigurationTest {
    @TempDir
    Path dir;

    @Test
    void demoBaselineUsesBundledTlsButNoTestProtocolFeatures() throws Exception {
        Path secrets = dir.resolve("properties");
        Files.writeString(secrets, "MAIL_HOSTNAME=mail.example.test\nMTA_DB_PASSWORD=test-only\nMAILBOX_DB_PASSWORD=test-only\nROBIN_API_AUTH=fixture:synthetic\n");
        String previous = System.getProperty("secrets.file");
        System.setProperty("secrets.file", secrets.toString());
        try {
            ServerConfig server = new ServerConfig(".suite/cfg/server.json5");
            assertEquals("mail.example.test", server.getHostname());
            assertFalse(server.isChaosHeaders());
            assertFalse(server.isXclientEnabled());
            assertFalse(server.isRenameHeaderEnabled());
            assertTrue(server.isAllowSelfSigned());
            assertEquals("", server.getPemCertPath());
            assertEquals("", server.getPemKeyPath());
            assertEquals("/usr/local/robin/keystore.jks", server.getKeyStore());
            assertEquals("avengers", server.getKeyStorePassword());
            assertTrue(server.isAuth());
            assertTrue(server.isStartTls());
        } finally {
            if (previous == null) {
                System.clearProperty("secrets.file");
            } else {
                System.setProperty("secrets.file", previous);
            }
        }
    }

    @Test
    void productionTemplateUsesOperatorPemAndRealDelivery() throws Exception {
        Path secrets = dir.resolve("properties");
        Files.writeString(secrets, "MAIL_HOSTNAME=mail.example.test\nMTA_DB_PASSWORD=test-only\nMAILBOX_DB_PASSWORD=test-only\nROBIN_API_AUTH=fixture:synthetic\n"
                + "ROBIN_ADMIN_INGEST_API_KEY=test-only-ingest-key\n");
        String previous = System.getProperty("secrets.file");
        System.setProperty("secrets.file", secrets.toString());
        try {
            ServerConfig productionServer = new ServerConfig(".suite/cfg-production/server.json5");
            assertEquals("mail.example.test", productionServer.getHostname());
            assertFalse(productionServer.isAllowSelfSigned());
            assertEquals("", productionServer.getTrustStore());
            assertEquals("/run/robin-tls/fullchain.pem", productionServer.getPemCertPath());
            assertEquals("/run/robin-tls/privkey.pem", productionServer.getPemKeyPath());
            assertEquals(25, productionServer.getSmtpPort());
            assertEquals(465, productionServer.getSecurePort());
            assertEquals(587, productionServer.getSubmissionPort());
            assertTrue(productionServer.isAuth());
            assertTrue(productionServer.isStartTls());

            ServerConfig baseServer = new ServerConfig(".suite/cfg/server.json5");
            assertFalse(baseServer.getUsers().isListEnabled());
            assertTrue(baseServer.getDovecot().isAuthSqlEnabled());
            assertTrue(baseServer.getDovecot().isUserLookup());
            assertTrue(baseServer.getClamAV().getBooleanProperty("enabled"));
            assertTrue(baseServer.getRspamd().isEnabled());
            assertFalse(baseServer.getRspamd().isDiscardEnabled());
            assertTrue(baseServer.getRelay().getBooleanProperty("enabled"));
            assertFalse(baseServer.getRelay().getBooleanProperty("inboundEnabled"));
            assertTrue(baseServer.getRelay().getBooleanProperty("outboundEnabled"));
            assertTrue(baseServer.getRelay().getBooleanProperty("outboundMxEnabled"));
            assertFalse(baseServer.getStorage().getBooleanProperty("localMailbox"));
            assertTrue(baseServer.getStorage().getBooleanProperty("disableRenameHeader"));
            List<?> demoBots = new BasicConfig(".suite/cfg/bots.json5").getListProperty("bots");
            assertFalse(demoBots.isEmpty());
            // Every bot that posts to Robin Admin signs in with the suite's own key.
            for (Object bot : demoBots) {
                Map<?, ?> definition = (Map<?, ?>) bot;
                if (definition.containsKey("endpoint")) {
                    assertEquals("bearer", definition.get("authType"));
                    assertEquals("test-only-ingest-key", definition.get("authValue"));
                }
            }
            assertTrue(new BasicConfig(".suite/cfg-production/bots.json5").getListProperty("bots").isEmpty());

            // The demo signs with Robin Admin's keys; production leaves signing to Rspamd alone.
            RspamdConfig.DkimSigningConfig demoSigning = baseServer.getRspamd().getDkimSigning();
            assertTrue(demoSigning.isEnabled());
            assertEquals("robin-admin", demoSigning.getKeySource());
            assertEquals("http://admin-backend:3001", demoSigning.getRobinAdmin().getUrl());
            assertEquals("/run/secrets/robin_admin_dkim_api_key", demoSigning.getRobinAdmin().getApiKeyFile());
            RspamdConfig productionRspamd = new RspamdConfig(
                    new BasicConfig(".suite/cfg-production/rspamd.json5").getMap());
            assertTrue(productionRspamd.isDkimSigningRequired());
            assertFalse(productionRspamd.getDkimSigning().isEnabled());
            assertEquals("robin-admin", productionRspamd.getDkimSigning().getKeySource());
            productionRspamd.getDkimSigning().validate();
        } finally {
            if (previous == null) {
                System.clearProperty("secrets.file");
            } else {
                System.setProperty("secrets.file", previous);
            }
        }
    }

    @Test
    void shippedListenerPoolsLeaveRoomForManyClients() throws Exception {
        Path secrets = dir.resolve("properties");
        Files.writeString(secrets, "MAIL_HOSTNAME=mail.example.test\nMTA_DB_PASSWORD=test-only\nMAILBOX_DB_PASSWORD=test-only\nROBIN_API_AUTH=fixture:synthetic\n");
        String previous = System.getProperty("secrets.file");
        System.setProperty("secrets.file", secrets.toString());
        try {
            for (String path : List.of("cfg/server.json5", ".suite/cfg/server.json5", ".suite/cfg-production/server.json5")) {
                ServerConfig server = new ServerConfig(path);
                for (ListenerConfig listener : List.of(server.getSmtpConfig(), server.getSecureConfig(), server.getSubmissionConfig())) {
                    // A few client IPs at their per-IP limit must not occupy every worker.
                    assertTrue(listener.getMaximumPoolSize() >= listener.getMaxTotalConnections(), path);
                    assertTrue(listener.getMaximumPoolSize() >= 5 * listener.getMaxConnectionsPerIp(), path);
                }
                // The limit counts the sessions of every listener of the node, so mail arriving on
                // port 25 must reach its own before the submission listeners reach theirs.
                for (ListenerConfig submission : List.of(server.getSecureConfig(), server.getSubmissionConfig())) {
                    assertTrue(submission.getMaxTotalConnections() > server.getSmtpConfig().getMaxTotalConnections(), path);
                }
            }
        } finally {
            if (previous == null) {
                System.clearProperty("secrets.file");
            } else {
                System.setProperty("secrets.file", previous);
            }
        }
    }

    @Test
    void suiteListenersSetEveryShippedListenerKey() throws Exception {
        Path secrets = dir.resolve("properties");
        Files.writeString(secrets, "MAIL_HOSTNAME=mail.example.test\nMTA_DB_PASSWORD=test-only\nMAILBOX_DB_PASSWORD=test-only\nROBIN_API_AUTH=fixture:synthetic\n");
        String previous = System.getProperty("secrets.file");
        System.setProperty("secrets.file", secrets.toString());
        try {
            // The suite lists its listener limits in full, so a limit added to the shipped
            // configuration must be added there too; these two are left to their defaults.
            Set<String> optional = Set.of("requireAuthentication", "skipFromValidation");
            ServerConfig shipped = new ServerConfig("cfg/server.json5");
            for (String path : List.of(".suite/cfg/server.json5", ".suite/cfg-production/server.json5")) {
                ServerConfig suite = new ServerConfig(path);
                assertTrue(suite.getMap().containsKey("ipv6PrefixLength"), path + " ipv6PrefixLength");
                Map<String, ListenerConfig> listeners = Map.of(
                        "smtpConfig", suite.getSmtpConfig(),
                        "secureConfig", suite.getSecureConfig(),
                        "submissionConfig", suite.getSubmissionConfig());
                Map<String, ListenerConfig> reference = Map.of(
                        "smtpConfig", shipped.getSmtpConfig(),
                        "secureConfig", shipped.getSecureConfig(),
                        "submissionConfig", shipped.getSubmissionConfig());
                for (String name : listeners.keySet()) {
                    Set<String> missing = new TreeSet<>(reference.get(name).getMap().keySet());
                    missing.removeAll(listeners.get(name).getMap().keySet());
                    missing.removeAll(optional);
                    assertEquals(Set.of(), missing, path + " " + name);
                }
            }
        } finally {
            if (previous == null) {
                System.clearProperty("secrets.file");
            } else {
                System.setProperty("secrets.file", previous);
            }
        }
    }
}
