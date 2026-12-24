package com.mimecast.robin.endpoints;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SecretRedactorTest {

    @Test
    void secretVariablesAreHidden() {
        assertEquals("[redacted]", SecretRedactor.redactVariable("ROBIN_API_AUTH", "admin:stark"));
        assertEquals("[redacted]", SecretRedactor.redactVariable("PGPASSWORD", "stark"));
        assertEquals("[redacted]", SecretRedactor.redactVariable("javax.net.ssl.keyStorePassword", "stark"));
        assertEquals("/usr/bin:/bin", SecretRedactor.redactVariable("PATH", "/usr/bin:/bin"));
        assertEquals("postgres://robin:[redacted]@db/robin",
                SecretRedactor.redactVariable("DATABASE_URL", "postgres://robin:stark@db/robin"));
    }

    @Test
    void secretConfigurationValuesAreHiddenAndOthersKept() {
        Object redacted = SecretRedactor.redact(Map.of(
                "hostname", "example.com",
                "authValue", "",
                "users", Map.of("list", List.of(Map.of("name", "tony", "pass", "stark"))),
                "vault", Map.of("token", "s.abc", "enabled", true)));

        assertEquals(Map.of(
                "hostname", "example.com",
                "authValue", "",
                "users", Map.of("list", List.of(Map.of("name", "tony", "pass", "[redacted]"))),
                "vault", Map.of("token", "[redacted]", "enabled", true)), redacted);
    }

    @Test
    void aSwitchUnderASecretNameIsShown() {
        assertEquals(Map.of("auth", true), SecretRedactor.redact(Map.of("auth", true)));
        assertEquals(Map.of("auth", SecretRedactor.REDACTED), SecretRedactor.redact(Map.of("auth", "key")));
    }

    @Test
    void namesAreJudgedByTheirLastWord() {
        for (String secret : new String[]{"auth", "authValue", "pass", "apiKey", "secretKey", "keyStorePassword",
                "DB_PWD", "PGPASSWORD", "ROBIN_API_AUTH", "AWS_SECRET_ACCESS_KEY", "X-Api-Key", "Authorization", "token",
                "allowedTokens", "apiKeys", "passwords", "CLIENT_SECRETS", "credentials", "keyPassphrase", "PASSPHRASE"}) {
            assertTrue(SecretRedactor.isSecret(secret), secret);
        }
        for (String shown : new String[]{"keyTtlSeconds", "keyPath", "keystore", "queueKey", "passwordQuery",
                "authType", "authFailures", "tokenFile", "AWS_ACCESS_KEY_ID", "hostname", "queueKeys", "allowedHosts",
                "compress", "s"}) {
            assertFalse(SecretRedactor.isSecret(shown), shown);
        }
    }

    @Test
    void aListOfSecretsIsHiddenWhole() {
        assertEquals(Map.of("bot", Map.of("allowedIps", List.of("192.0.2.1"), "allowedTokens", "[redacted]")),
                SecretRedactor.redact(Map.of("bot", Map.of("allowedIps", List.of("192.0.2.1"),
                        "allowedTokens", List.of("stark", "potts")))));
    }

    @Test
    void secretsSetInsideValuesAreHidden() {
        assertEquals(Map.of("humio", Map.of("auth", "[redacted]", "url", "https://humio.example.com/")),
                SecretRedactor.redact(Map.of("humio", Map.of("auth", "key", "url", "https://humio.example.com/"))));
        assertEquals("jdbc:mysql://db/robin?user=robin&password=[redacted]&ssl=true",
                SecretRedactor.redact("jdbc:mysql://db/robin?user=robin&password=stark&ssl=true"));
        assertEquals("jdbc:sqlserver://db;user=robin;pwd=[redacted]",
                SecretRedactor.redact("jdbc:sqlserver://db;user=robin;pwd=stark"));
        assertEquals("-Xmx1g -Dmail.smtp.password=[redacted] -Dfile.encoding=UTF-8",
                SecretRedactor.redactVariable("JAVA_TOOL_OPTIONS", "-Xmx1g -Dmail.smtp.password=stark -Dfile.encoding=UTF-8"));
    }
}
