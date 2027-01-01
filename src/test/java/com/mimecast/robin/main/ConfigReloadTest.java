package com.mimecast.robin.main;

import com.mimecast.robin.config.ConfigLoader;
import com.mimecast.robin.config.ConfigSourceFingerprint;
import com.mimecast.robin.config.store.ConfigStoreSyncManager;
import com.mimecast.robin.smtp.connection.LogCapture;
import com.mimecast.robin.smtp.security.BlocklistMatcher;
import com.mimecast.robin.smtp.security.DefaultTLSSocket;
import com.mimecast.robin.smtp.security.TestCertificate;
import com.mimecast.robin.smtp.security.WhitelistMatcher;
import com.mimecast.robin.storage.stalwart.StalwartApiClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.net.ssl.SSLContext;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
class ConfigReloadTest {
    @TempDir
    Path directory;

    @BeforeEach
    void setUp() throws Exception {
        ConfigStoreSyncManager.setConfigDir(directory.toString());
        Files.writeString(directory.resolve("properties.json5"),
                "{propertiesAutoReload:{enabled:false},serverAutoReload:{enabled:false}}");
        Files.writeString(directory.resolve("server.json5"), "{hostname:'before.test'}");
        Config.initProperties(directory.resolve("properties.json5").toString());
        Config.initServer(directory.resolve("server.json5").toString());
    }

    @AfterEach
    void restore() throws Exception {
        ConfigLoader.load("src/test/resources/cfg/");
    }

    @Test
    void manualReloadWorksWithoutAutomaticSchedulingAndReportsRestartBoundary() throws Exception {
        String source = "{hostname:'after.test',submissionConfig:{messageSizeLimit:20971520}}";
        Files.writeString(directory.resolve("server.json5"), source);
        Files.writeString(directory.resolve("rspamd.json5"), "{enabled:true,timeout:17}");

        Map<String, Object> response = Config.triggerReload();

        assertEquals(true, response.get("applied"));
        assertEquals("configuration-snapshot", response.get("scope"));
        assertEquals(true, response.get("restartRequired"));
        assertEquals("after.test", Config.getServer().getHostname());
        assertEquals(20971520, Config.getServer().getSubmissionConfig().getEmailSizeLimit());
        assertEquals(17, Config.getServer().getRspamd().getTimeout());
        Map<?, ?> sources = (Map<?, ?>) response.get("sourceFiles");
        assertEquals(ConfigSourceFingerprint.sha256(source), ((Map<?, ?>) sources.get("server.json5")).get("sha256"));
        assertNotNull(sources.get("rspamd.json5"));
        assertFalse(response.toString().contains("hostname"));
    }

    @Test
    void aReloadThatStopsAllowingSelfSignedCertificatesAppliesToNewConnections() throws Exception {
        Files.writeString(directory.resolve("server.json5"), "{allowSelfSigned:true}");
        Config.triggerReload();
        SSLContext permissive = DefaultTLSSocket.getClientContext();
        assertSame(permissive, DefaultTLSSocket.getClientContext());

        Files.writeString(directory.resolve("server.json5"), "{allowSelfSigned:false,truststore:''}");
        Config.triggerReload();

        assertNotSame(permissive, DefaultTLSSocket.getClientContext());
        Config.initServer(directory.resolve("server.json5").toString());
        assertNotSame(permissive, DefaultTLSSocket.getClientContext());
    }

    @Test
    void aReloadThatLeavesTheTrustAsItWasKeepsTheTlsContextAndTheStalwartClient() throws Exception {
        TestCertificate certificate = new TestCertificate(directory);
        String store = certificate.trustStore().get("truststore").toString().replace('\\', '/');
        Files.writeString(directory.resolve("server.json5"), "{hostname:'one.test',truststore:'" + store
                + "',truststorepassword:'" + certificate.trustStore().get("truststorepassword") + "'}");
        Files.writeString(directory.resolve("stalwart.json5"), "{enabled:true,baseUrl:'https://localhost:1'}");
        Config.triggerReload();
        SSLContext context = DefaultTLSSocket.getClientContext();
        StalwartApiClient client = StalwartApiClient.shared();

        // Another setting changes, as does the time of every reload.
        Files.writeString(directory.resolve("server.json5"), Files.readString(directory.resolve("server.json5"))
                .replace("one.test", "two.test"));
        Config.triggerReload();

        assertEquals("two.test", Config.getServer().getHostname());
        assertSame(context, DefaultTLSSocket.getClientContext());
        assertSame(client, StalwartApiClient.shared(), "Its connections, session and lookups are kept");

        // The same file name with other certificates in it is another trust.
        Path file = Path.of(store);
        Files.setLastModifiedTime(file, FileTime.fromMillis(Files.getLastModifiedTime(file).toMillis() + 10_000));
        Config.triggerReload();

        assertNotSame(context, DefaultTLSSocket.getClientContext());
        assertNotSame(client, StalwartApiClient.shared());
    }

    @Test
    void scheduledReloadKeepsTheCustomPropertiesFile() throws Exception {
        Files.writeString(directory.resolve("properties.json5"),
                "{properties:'custom.json5',propertiesAutoReload:{enabled:false},serverAutoReload:{enabled:false}}");
        Files.writeString(directory.resolve("custom.json5"), "{customValue:'kept'}");

        Config.reloadProperties(directory.resolve("properties.json5").toString());

        assertEquals("kept", Config.getProperties().getStringProperty("customValue"));
    }

    @Test
    void aScheduledReloadThatFailsLogsWhy() {
        try (LogCapture capture = new LogCapture(Config.class)) {
            Config.reloadProperties(directory.resolve("missing.json5").toString());

            assertTrue(capture.getLog().contains("prior snapshot retained") && capture.getLog().contains("missing.json5"),
                    capture.getLog());
        }
    }

    @Test
    void invalidExternalFileDoesNotPublishHalfReloadedSnapshot() throws Exception {
        var originalProperties = Config.getProperties();
        var originalServer = Config.getServer();
        Files.writeString(directory.resolve("properties.json5"), "{newValue:true}");
        Files.writeString(directory.resolve("server.json5"), "{hostname:'should-not-apply.test'}");
        Files.writeString(directory.resolve("rspamd.json5"), "{broken:");

        assertThrows(RuntimeException.class, Config::triggerReload);

        assertSame(originalProperties, Config.getProperties());
        assertSame(originalServer, Config.getServer());
        assertEquals("before.test", Config.getServer().getHostname());
    }

    @Test
    void aLookupPoolSettingOutOfBoundsRefusesTheReload() throws Exception {
        var originalServer = Config.getServer();
        Files.writeString(directory.resolve("server.json5"), "{hostname:'should-not-apply.test'}");
        Files.writeString(directory.resolve("dovecot.json5"), "{authSql:{connectionTimeoutMillis:0}}");

        assertThrows(IllegalStateException.class, Config::triggerReload);

        assertSame(originalServer, Config.getServer());
        assertEquals("before.test", Config.getServer().getHostname());
    }

    @Test
    void aSigningPoolSettingOutOfBoundsRefusesTheReload() throws Exception {
        var originalServer = Config.getServer();
        Files.writeString(directory.resolve("rspamd.json5"), "{dkimSigning:{enabled:true,maxPoolSize:0}}");

        IllegalStateException reload = assertThrows(IllegalStateException.class, Config::triggerReload);

        assertEquals("rspamd.json5 dkimSigning: maxPoolSize must be between 1 and 16", reload.getCause().getMessage());
        assertSame(originalServer, Config.getServer());
    }

    @Test
    void aRobinAdminKeySourceWithoutItsApiKeyFileRefusesStartup() throws Exception {
        Path apiKey = directory.resolve("robin_admin_dkim_api_key");
        Files.writeString(directory.resolve("rspamd.json5"), "{dkimSigning:{enabled:true,keySource:'robin-admin',"
                + "robinAdmin:{url:'http://admin-backend:3001',apiKeyFile:'" + apiKey.toString().replace('\\', '/')
                + "'}}}");

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> Config.initServer(directory.resolve("server.json5").toString()));
        assertTrue(refused.getMessage().startsWith("rspamd.json5 dkimSigning: robinAdmin.apiKeyFile cannot be read: "),
                refused.getMessage());

        Files.writeString(apiKey, "secret-api-key\n");
        Config.initServer(directory.resolve("server.json5").toString());
        assertEquals("robin-admin", Config.getServer().getRspamd().getDkimSigning().getKeySource());
    }

    @Test
    void aLookupPoolSettingOutOfBoundsRefusesStartup() throws Exception {
        Files.writeString(directory.resolve("dovecot.json5"), "{authSql:{socketTimeoutSeconds:-1}}");

        var error = assertThrows(IllegalArgumentException.class,
                () -> Config.initServer(directory.resolve("server.json5").toString()));
        assertEquals("dovecot.json5: authSql.socketTimeoutSeconds must be between 0 and 600", error.getMessage());
    }

    @Test
    void aSharedLimitsRedisSettingOutOfBoundsRefusesStartupAndTheReload() throws Exception {
        var originalServer = Config.getServer();
        Files.writeString(directory.resolve("distributed-rate.json5"), "{enabled:true,poolMaxTotal:0}");

        var reload = assertThrows(IllegalStateException.class, Config::triggerReload);
        assertEquals("distributed-rate.json5: poolMaxTotal must be between 1 and 1000", reload.getCause().getMessage());
        assertSame(originalServer, Config.getServer());
        assertThrows(IllegalArgumentException.class,
                () -> Config.initServer(directory.resolve("server.json5").toString()));

        Files.writeString(directory.resolve("distributed-rate.json5"), "{enabled:false,poolMaxTotal:0}");
        assertDoesNotThrow(() -> Config.initServer(directory.resolve("server.json5").toString()),
                "Settings of a Redis not used are not checked");
    }

    @Test
    void anAdaptiveRateSwitchThatIsNotABooleanRefusesStartupAndTheReload() throws Exception {
        var originalServer = Config.getServer();
        Files.writeString(directory.resolve("server.json5"), "{hostname:'should-not-apply.test',adaptiveRate:{enabled:'true'}}");

        assertThrows(IllegalStateException.class, Config::triggerReload);
        assertSame(originalServer, Config.getServer());
        var error = assertThrows(IllegalArgumentException.class,
                () -> Config.initServer(directory.resolve("server.json5").toString()));
        assertEquals("server.json5 adaptiveRate: enabled must be true or false: true", error.getMessage());
    }

    @Test
    void aTrustedLoadBalancerThatIsNotAnAddressRefusesStartupAndTheReload() throws Exception {
        var originalServer = Config.getServer();
        Files.writeString(directory.resolve("server.json5"),
                "{hostname:'should-not-apply.test',submissionConfig:{proxyProtocolTrusted:['10.0.0.0/24','balancer.example.com']}}");

        assertThrows(IllegalStateException.class, Config::triggerReload);
        assertSame(originalServer, Config.getServer());
        var error = assertThrows(IllegalArgumentException.class,
                () -> Config.initServer(directory.resolve("server.json5").toString()));
        assertEquals("server.json5 submissionConfig: proxyProtocolTrusted: Not an IP address or CIDR block: balancer.example.com",
                error.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"blocklist", "whitelist"})
    void aBlocklistOrWhitelistEntryThatIsNotAnAddressRefusesStartupAndTheReload(String list) throws Exception {
        var originalServer = Config.getServer();
        // Forms that a name lookup once read as addresses, and a host name: none would match a client.
        for (String entry : List.of("192.168.001.001", "10.0.0/24", "[2001:db8::1]", "10.0.0.0/24/",
                "mail.example.com")) {
            Files.writeString(directory.resolve(list + ".json5"),
                    "{enabled:true,entries:['10.0.0.0/24','2001:db8::/32','" + entry + "']}");

            assertThrows(IllegalStateException.class, Config::triggerReload, entry);
            assertSame(originalServer, Config.getServer());
            var error = assertThrows(IllegalArgumentException.class,
                    () -> Config.initServer(directory.resolve("server.json5").toString()), entry);
            assertEquals(list + ".json5: entries: Not an IP address or CIDR block: " + entry, error.getMessage());
        }

        Files.writeString(directory.resolve(list + ".json5"), "{enabled:false,entries:['mail.example.com']}");
        assertDoesNotThrow(() -> Config.initServer(directory.resolve("server.json5").toString()),
                "The entries of a list not used are not checked");
        Files.writeString(directory.resolve(list + ".json5"), "{enabled:true,entries:[' 10.0.0.0/24 ','2001:db8::1']}");
        assertDoesNotThrow(() -> Config.initServer(directory.resolve("server.json5").toString()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"blocklist", "whitelist"})
    void aListOfAddressesEndingInACommaIsReadWithoutAnEmptyEntry(String list) throws Exception {
        Files.writeString(directory.resolve(list + ".json5"), "{enabled:true,entries:['10.0.0.0/24', ' ',]}");
        Files.writeString(directory.resolve("server.json5"),
                "{hostname:'lists.test',submissionConfig:{proxyProtocolTrusted:['192.0.2.0/24',]}}");

        assertDoesNotThrow(() -> Config.initServer(directory.resolve("server.json5").toString()));

        assertEquals(1, Config.getServer().getSubmissionConfig().getProxyProtocolTrusted().size());
        assertTrue(list.equals("blocklist")
                ? BlocklistMatcher.isBlocked("10.0.0.9", Config.getServer().getBlocklistConfig())
                : WhitelistMatcher.isWhitelisted("10.0.0.9", Config.getServer().getWhitelistConfig()));
        assertFalse(list.equals("blocklist")
                ? BlocklistMatcher.isBlocked("192.0.2.9", Config.getServer().getBlocklistConfig())
                : WhitelistMatcher.isWhitelisted("192.0.2.9", Config.getServer().getWhitelistConfig()));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "blocklist | {enabled:true,entries:'10.0.0.0/24'} | entries must be a list: 10.0.0.0/24",
            "whitelist | {enabled:true,entries:'10.0.0.0/24'} | entries must be a list: 10.0.0.0/24",
            "blocklist | {enabled:'yes',entries:[]} | enabled must be true or false: yes",
            "whitelist | {enabled:'yes',entries:[]} | enabled must be true or false: yes"})
    void aBlocklistOrWhitelistSettingOfTheWrongTypeRefusesStartupAndTheReload(String list, String content, String message)
            throws Exception {
        var originalServer = Config.getServer();
        Files.writeString(directory.resolve(list + ".json5"), content);

        assertThrows(IllegalStateException.class, Config::triggerReload);
        assertSame(originalServer, Config.getServer());
        var error = assertThrows(IllegalArgumentException.class,
                () -> Config.initServer(directory.resolve("server.json5").toString()));
        assertEquals(list + ".json5: " + message, error.getMessage());

        Files.writeString(directory.resolve(list + ".json5"), "{enabled:null,entries:null}");
        assertDoesNotThrow(() -> Config.initServer(directory.resolve("server.json5").toString()),
                "A setting left without a value is one left out");
    }

    @Test
    void aQueueRedisSettingOutOfBoundsRefusesStartup() throws Exception {
        Files.writeString(directory.resolve("queue.json5"), "{queueRedis:{enabled:true,timeoutMillis:10}}");

        var error = assertThrows(IllegalArgumentException.class,
                () -> Config.initServer(directory.resolve("server.json5").toString()));
        assertEquals("queue.json5 queueRedis: timeoutMillis must be between 50 and 30000", error.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{nodeId:3}|queue.json5: nodeId must be text: 3.0",
            "{retry:{growthFactor:0.5}}|queue.json5 retry: Invalid queue retry configuration",
            "{retry:{firstWaitMinutes:'five'}}|queue.json5 retry: firstWaitMinutes must be a number: five"})
    void aQueueSettingThatCannotBeUsedRefusesStartupAndTheReload(String queue, String message) throws Exception {
        var originalServer = Config.getServer();
        Files.writeString(directory.resolve("queue.json5"), queue);

        var reload = assertThrows(IllegalStateException.class, Config::triggerReload);
        assertSame(originalServer, Config.getServer());
        var error = assertThrows(IllegalArgumentException.class,
                () -> Config.initServer(directory.resolve("server.json5").toString()));
        assertEquals(message, error.getMessage());
        assertEquals(message, reload.getCause().getMessage());
    }

    @Test
    void aSecurityRecordSettingOutOfBoundsNamesItsSectionAndRefusesStartupAndTheReload() throws Exception {
        var originalServer = Config.getServer();
        Files.writeString(directory.resolve("server.json5"),
                "{securityRecord:{pgsql:{enabled:true,username:'robin',password:'secret',maxPoolSize:17}}}");

        var reload = assertThrows(IllegalStateException.class, Config::triggerReload);
        assertSame(originalServer, Config.getServer());
        var error = assertThrows(IllegalArgumentException.class,
                () -> Config.initServer(directory.resolve("server.json5").toString()));
        assertEquals("server.json5 securityRecord.pgsql: maxPoolSize must be between 1 and 16", error.getMessage());
        assertEquals(error.getMessage(), reload.getCause().getMessage());
    }
}
