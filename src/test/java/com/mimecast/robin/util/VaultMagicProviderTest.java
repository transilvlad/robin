package com.mimecast.robin.util;

import com.mimecast.robin.config.ConfigMapper;
import com.mimecast.robin.config.client.CaseConfig;
import com.mimecast.robin.config.server.ServerConfig;
import com.mimecast.robin.endpoints.ApiEndpointUtils;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Server;
import com.mimecast.robin.smtp.session.Session;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for VaultMagicProvider.
 */
@ExtendWith(VaultClientMockExtension.class)
@Execution(ExecutionMode.SAME_THREAD)
class VaultMagicProviderTest {

    private VaultClient vaultClient;
    private Session session;

    @BeforeEach
    void setUp() {
        // Create VaultClient for testing
        vaultClient = new VaultClient.Builder()
                .withAddress("http://localhost:8200")
                .withToken("test-token")
                .build();

        VaultMagicProvider.initialize(vaultClient);
        session = new Session();
    }

    @AfterEach
    void tearDown() {
        VaultMagicProvider.clearCache();
        VaultMagicProvider.initialize(new VaultClient.Builder().withEnabled(false).build());
    }

    @Test
    void testInitialization() {
        assertTrue(VaultMagicProvider.isEnabled());
    }

    @Test
    void testGetSecretNotFound() {
        String secret = VaultMagicProvider.getSecret("nonexistent");
        assertNull(secret);
    }

    @Test
    void serverConfigurationNamesVaultSecrets() {
        useMockVault();

        assertEquals("Bearer superSecretPassword123", Magic.configMagicReplace("Bearer {$vault.keystore.password}", session));
        ServerConfig config = new ServerConfig(Map.of("api", Map.of("authType", "basic",
                "authValue", "{$vault.keystore.username}:{$vault.keystore.password}")));
        assertEquals("admin:superSecretPassword123", config.getApi().getStringProperty("authValue"));
    }

    @Test
    void aVaultSecretThatIsMissingIsNotReplacedByItsReference() {
        useMockVault();

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> Magic.configMagicReplace("{$vault.keystore.absent}", session));
        assertEquals("Missing required Vault secret: vault.keystore.absent", error.getMessage());
        // Only names of Vault secrets are looked up there.
        assertEquals("{$unknown.name}", Magic.configMagicReplace("{$unknown.name}", session));
    }

    @Test
    void valuesFromOutsideTheConfigurationCannotReadVault() {
        useMockVault();

        assertEquals("{$vault.keystore.password}", Magic.magicReplace("{$vault.keystore.password}", session));
        for (Object value : new Object[]{1, true, Map.of()}) {
            session.putMagic("vault.keystore.password", value);
            assertEquals("{$vault.keystore.password}", Magic.magicReplace("{$vault.keystore.password}", session), value.toString());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "null", "true", "{}", "'{$vault.keystore.password}'"})
    void anApiRequestCannotReadVaultThroughVariablesOfItsOwn(String value) throws Exception {
        useMockVault();
        String body = "{'$': {'vault.keystore.password': " + value + ", 'copy': '{$vault.keystore.password}'},"
                + " 'route': '{$vault.keystore.password}', 'envelopes': [{'mail': 'a@example.com', 'rcpt': ['b@example.com'],"
                + " 'subject': '{$vault.keystore.password}', 'message': '{$vault.keystore.password}'}]}";
        CaseConfig request = ApiEndpointUtils.buildCaseConfig(ApiEndpointUtils.parseJsonBody(
                new ByteArrayInputStream(body.replace('\'', '"').getBytes(StandardCharsets.UTF_8))));

        new ConfigMapper(request).mapTo(session);

        assertEquals("{$vault.keystore.password}", session.getMagic("copy"));
        assertEquals("{$vault.keystore.password}", request.getStringProperty("route"));
        assertEquals("{$vault.keystore.password}", Magic.magicReplace("{$vault.keystore.password}", session));
        assertFalse(ApiEndpointUtils.getGson().toJson(session).contains("superSecretPassword123"));
        // Nor can such a variable take the place of the secret in the configuration.
        assertEquals("superSecretPassword123", Magic.configMagicReplace("{$vault.keystore.password}", session));
    }

    @Test
    void aSecretLosesTheLineBreakItsFileEndedWith() {
        useMockVault();

        assertEquals("Bearer tokenFromAFile", Magic.configMagicReplace("Bearer {$vault.file.token}", session));
    }

    @Test
    void aReferenceIsNotUsedAsThePasswordWhenTheVaultClientCannotBeMade() throws Exception {
        Object original = Config.getServer().getMap().get("vault");
        Config.getServer().getMap().put("vault", Map.of("enabled", true, "token", "test-token", "address", "http://[broken",
                "connectTimeout", -1));
        VaultMagicProvider.initialize(new VaultClient.Builder().withEnabled(false).build());
        try {
            Method initializeVault = Server.class.getDeclaredMethod("initializeVault");
            initializeVault.setAccessible(true);
            initializeVault.invoke(null);

            IllegalStateException error = assertThrows(IllegalStateException.class,
                    () -> Magic.configMagicReplace("{$vault.keystore.password}", session));
            assertEquals("Missing required Vault secret: vault.keystore.password", error.getMessage());
        } finally {
            if (original == null) {
                Config.getServer().getMap().remove("vault");
            } else {
                Config.getServer().getMap().put("vault", original);
            }
        }
    }

    private static void useMockVault() {
        VaultMagicProvider.initialize(new VaultClient.Builder()
                .withAddress("http://localhost:" + VaultClientMockExtension.getMockServerPort(VaultMagicProviderTest.class))
                .withToken("test-token")
                .build());
    }

    @Test
    void testNullClientInitialization() {
        VaultMagicProvider.initialize(null);
        // Should not throw exception, just log warning
    }
}

