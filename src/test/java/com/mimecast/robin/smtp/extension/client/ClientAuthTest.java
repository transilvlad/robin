package com.mimecast.robin.smtp.extension.client;

import com.mimecast.robin.endpoints.ApiEndpointUtils;
import com.mimecast.robin.main.Foundation;
import com.mimecast.robin.smtp.auth.DigestMD5Client;
import com.mimecast.robin.smtp.auth.DigestCache;
import com.mimecast.robin.smtp.auth.InstanceDigestCache;
import com.mimecast.robin.smtp.auth.NotRandom;
import com.mimecast.robin.smtp.connection.ConnectionMock;
import com.mimecast.robin.smtp.connection.LogCapture;
import com.mimecast.robin.smtp.connection.SmtpFoundation;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import javax.naming.ConfigurationException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;

class ClientAuthTest {

    private DigestCache digestCache;

    @BeforeAll
    static void before() throws ConfigurationException {
        Foundation.init("src/test/resources/cfg/");
    }

    @BeforeEach
    void setUp() {
        digestCache = new InstanceDigestCache();
    }

    class ClientAuthMock extends ClientAuth {
        @Override
        protected DigestMD5Client digestMD5ClientFactory() {
            DigestMD5Client client = super.digestMD5ClientFactory();
            client.setRandom(new NotRandom("whatever"));
            client.setDigestDatabase(new InstanceDigestCache());
            return client;
        }
    }

    class ClientAuthSubsequentMock extends ClientAuth {
        @Override
        protected DigestMD5Client digestMD5ClientFactory() {
            DigestMD5Client client = super.digestMD5ClientFactory();
            client.setRandom(new NotRandom("whatever"));
            client.setDigestDatabase(digestCache);
            return client;
        }
    }

    private ConnectionMock getConnection(StringBuilder stringBuilder) {
        ConnectionMock connection = new ConnectionMock(stringBuilder);
        connection.getSession()
                .setEhlo("example.com")
                .setUsername("tony@example.com")
                .setPassword("stark");
        connection.getSession().setEhloAuth(Arrays.asList("digest-md5", "login", "plain"));
        return connection;
    }

    @Test
    void process() throws IOException {
        StringBuilder stringBuilder = new StringBuilder();
        ConnectionMock connection = getConnection(stringBuilder);
        connection.getSession().setEhloAuth(new ArrayList<>());

        ClientAuth auth = new ClientAuthMock();
        boolean process = auth.process(connection);

        assertFalse(false);
        assertEquals(0, connection.getSession().getSessionTransactionList().getEnvelopes().size());
        assertEquals(0, connection.getSession().getSessionTransactionList().getTransactions().size());
    }

    @Test
    void processDigestMD5True() throws IOException {
        StringBuilder stringBuilder = new StringBuilder()
                .append("334 cmVhbG09IiIsbm9uY2U9IkdySWZncEw5TGFCbUlZSzEyNnMwZGc9PSIscW9wPSJhdXRoIixjaGFyc2V0PSJ1dGYtOCIsYWxnb3JpdGhtPSJtZDUtc2VzcyI=\r\n")
                .append("334 cnNwYXV0aD1mOTdhNjllZjI0M2I0ZjY3MDY2ZTRhNmI3ZDMyYzg5NQ==\r\n")
                .append("235 2.7.0 Authorized\r\n");
        ConnectionMock connection = getConnection(stringBuilder);

        ClientAuth auth = new ClientAuthMock();
        boolean process = auth.process(connection);

        assertTrue(process);

        connection.parseLines();
        assertEquals("AUTH DIGEST-MD5\r\n", connection.getLine(1));
        assertEquals("" +
                        "dXNlcm5hbWU9InRvbnlAZXhhbXBsZS5jb20iLHJlYWxtPSIiLHFvcD1hdXRoLG5jPTAwMDAwMDAxLG5v" +
                        "bmNlPSJHcklmZ3BMOUxhQm1JWUsxMjZzMGRnPT0iLGNub25jZT0id2hhdGV2ZXIiLGRpZ2VzdC11cmk9" +
                        "InNtdHAvZXhhbXBsZS5jb20iLHJlc3BvbnNlPWZkYmY5YTYxMzU2YmI2NDcwNWZjZWEyMWUyYmRhOGRj" +
                        "\r\n",
                connection.getLine(2));

        assertEquals(1, connection.getSession().getSessionTransactionList().getTransactions().size());
        assertEquals("235 2.7.0 Authorized", connection.getSession().getSessionTransactionList().getLast("AUTH").getResponse());
        assertFalse(connection.getSession().getSessionTransactionList().getLast("AUTH").isError());
    }

    @Test
    void processDigestMD5Subsequent() throws IOException {
        StringBuilder stringBuilder = new StringBuilder()
                .append("334 cmVhbG09IiIsbm9uY2U9IkdySWZncEw5TGFCbUlZSzEyNnMwZGc9PSIscW9wPSJhdXRoIixjaGFyc2V0PSJ1dGYtOCIsYWxnb3JpdGhtPSJtZDUtc2VzcyI=\r\n")
                .append("334 cnNwYXV0aD1mOTdhNjllZjI0M2I0ZjY3MDY2ZTRhNmI3ZDMyYzg5NQ==\r\n")
                .append("235 2.7.0 Authorized\r\n");
        ConnectionMock connection = getConnection(stringBuilder);

        ClientAuth auth = new ClientAuthSubsequentMock();
        boolean process = auth.process(connection);

        assertTrue(process);

        // SECOND

        stringBuilder = new StringBuilder().append("235 2.7.0 Authorized\r\n");
        connection = getConnection(stringBuilder);

        auth = new ClientAuthSubsequentMock();
        process = auth.process(connection);

        assertTrue(process);

        connection.parseLines();
        assertEquals("AUTH DIGEST-MD5 " +
                        "dXNlcm5hbWU9InRvbnlAZXhhbXBsZS5jb20iLHJlYWxtPSIiLHFvcD1hdXRoLG5jPTAwMDAwMDAyLG5v" +
                        "bmNlPSJHcklmZ3BMOUxhQm1JWUsxMjZzMGRnPT0iLGNub25jZT0id2hhdGV2ZXIiLGRpZ2VzdC11cmk9" +
                        "InNtdHAvZXhhbXBsZS5jb20iLHJlc3BvbnNlPWZkYmY5YTYxMzU2YmI2NDcwNWZjZWEyMWUyYmRhOGRj" +
                        "\r\n",
                connection.getLine(1));

        assertEquals(1, connection.getSession().getSessionTransactionList().getTransactions().size());
        assertEquals("235 2.7.0 Authorized", connection.getSession().getSessionTransactionList().getLast("AUTH").getResponse());
        assertFalse(connection.getSession().getSessionTransactionList().getLast("AUTH").isError());
    }

    @Test
    void processDigestMD5FalseChallenge() throws IOException {
        StringBuilder stringBuilder = new StringBuilder()
                .append("504 5.7.4 Unrecognized authentication mechanism\r\n");
        ConnectionMock connection = getConnection(stringBuilder);

        ClientAuth auth = new ClientAuthMock();
        boolean process = auth.process(connection);

        assertFalse(process);

        assertEquals(1, connection.getSession().getSessionTransactionList().getTransactions().size());
        assertEquals("504 5.7.4 Unrecognized authentication mechanism", connection.getSession().getSessionTransactionList().getLast("AUTH").getResponse());
        assertTrue(connection.getSession().getSessionTransactionList().getLast("AUTH").isError());
    }

    @Test
    void processDigestMD5FalseResponse() throws IOException {
        StringBuilder stringBuilder = new StringBuilder()
                .append("334 cmVhbG09IiIsbm9uY2U9IkdySWZncEw5TGFCbUlZSzEyNnMwZGc9PSIscW9wPSJhdXRoIixjaGFyc2V0PSJ1dGYtOCIsYWxnb3JpdGhtPSJtZDUtc2VzcyI=\r\n")
                .append("535 5.7.1 Unauthorized\r\n");
        ConnectionMock connection = getConnection(stringBuilder);

        ClientAuth auth = new ClientAuthMock();
        boolean process = auth.process(connection);

        assertFalse(process);

        assertEquals(1, connection.getSession().getSessionTransactionList().getTransactions().size());
        assertEquals("535 5.7.1 Unauthorized", connection.getSession().getSessionTransactionList().getLast("AUTH").getResponse());
        assertTrue(connection.getSession().getSessionTransactionList().getLast("AUTH").isError());
    }

    @Test
    void processDigestMD5ServerClosesAfterTheResponse() throws IOException {
        StringBuilder stringBuilder = new StringBuilder()
                .append("334 cmVhbG09IiIsbm9uY2U9IkdySWZncEw5TGFCbUlZSzEyNnMwZGc9PSIscW9wPSJhdXRoIixjaGFyc2V0PSJ1dGYtOCIsYWxnb3JpdGhtPSJtZDUtc2VzcyI=\r\n");
        ConnectionMock connection = getConnection(stringBuilder);

        assertFalse(new ClientAuthMock().process(connection));

        assertEquals(1, connection.getSession().getSessionTransactionList().getTransactions().size());
        assertTrue(connection.getSession().getSessionTransactionList().getLast("AUTH").isError());
    }

    @Test
    void processDigestMD5FalseServer() throws IOException {
        StringBuilder stringBuilder = new StringBuilder()
                .append("334 cmVhbG09IiIsbm9uY2U9IkdySWZncEw5TGFCbUlZSzEyNnMwZGc9PSIscW9wPSJhdXRoIixjaGFyc2V0PSJ1dGYtOCIsYWxnb3JpdGhtPSJtZDUtc2VzcyI=\r\n")
                .append("334 cnNwYXV0aD02MzAyNjBjYjg4NTg0YmRjNTczNWU0YzNkY2M3YWIx==\r\n")
                .append("235 2.7.0 Authorized\r\n");
        ConnectionMock connection = getConnection(stringBuilder);

        ClientAuth auth = new ClientAuthMock();
        boolean process = auth.process(connection);

        assertFalse(process);

        connection.parseLines();
        assertEquals("AUTH DIGEST-MD5\r\n", connection.getLine(1));
        assertEquals("" +
                        "dXNlcm5hbWU9InRvbnlAZXhhbXBsZS5jb20iLHJlYWxtPSIiLHFvcD1hdXRoLG5jPTAwMDAwMDAxLG5v" +
                        "bmNlPSJHcklmZ3BMOUxhQm1JWUsxMjZzMGRnPT0iLGNub25jZT0id2hhdGV2ZXIiLGRpZ2VzdC11cmk9" +
                        "InNtdHAvZXhhbXBsZS5jb20iLHJlc3BvbnNlPWZkYmY5YTYxMzU2YmI2NDcwNWZjZWEyMWUyYmRhOGRj" +
                        "\r\n",
                connection.getLine(2));

        assertEquals(1, connection.getSession().getSessionTransactionList().getTransactions().size());
        assertFalse(connection.getSession().getSessionTransactionList().getLast("AUTH").isError());
    }

    @Test
    void configuredMechanismOverridesPreference() throws IOException {
        StringBuilder stringBuilder = new StringBuilder()
                .append("235 2.7.0 Authorized\r\n");
        ConnectionMock connection = getConnection(stringBuilder);
        connection.getSession().setAuthMechanism("PLAIN");

        ClientAuth auth = new ClientAuthMock();
        assertTrue(auth.process(connection));

        connection.parseLines();
        assertTrue(connection.getLine(1).startsWith("AUTH PLAIN "), connection.getLine(1));
        assertEquals("235 2.7.0 Authorized", connection.getSession().getSessionTransactionList().getLast("AUTH").getResponse());
    }

    @Test
    void configuredMechanismNotAdvertisedFails() throws IOException {
        StringBuilder stringBuilder = new StringBuilder();
        ConnectionMock connection = getConnection(stringBuilder);
        connection.getSession().setEhloAuth(Arrays.asList("login"));
        connection.getSession().setAuthMechanism("PLAIN");

        ClientAuth auth = new ClientAuthMock();
        assertFalse(auth.process(connection));
        assertEquals(0, connection.getSession().getSessionTransactionList().getTransactions().size());
    }

    @Test
    void processLoginOneStep() throws IOException {
        StringBuilder stringBuilder = new StringBuilder()
                .append("235 2.7.0 Authorized\r\n");
        ConnectionMock connection = getConnection(stringBuilder);
        connection.getSession().setEhloAuth(Arrays.asList("login", "plain"));
        connection.getSession().setAuthLoginCombined(true);

        ClientAuth auth = new ClientAuthMock();
        boolean process = auth.process(connection);

        assertTrue(process);

        connection.parseLines();
        assertEquals("AUTH LOGIN dG9ueUBleGFtcGxlLmNvbQ== c3Rhcms=\r\n", connection.getLine(1));

        assertEquals(1, connection.getSession().getSessionTransactionList().getTransactions().size());
        assertEquals("235 2.7.0 Authorized", connection.getSession().getSessionTransactionList().getLast("AUTH").getResponse());
        assertFalse(connection.getSession().getSessionTransactionList().getLast("AUTH").isError());
    }

    @Test
    void processLoginTwoStep() throws IOException {
        StringBuilder stringBuilder = new StringBuilder()
                .append("334 UGFzc3dvcmQ6\r\n")
                .append("235 2.7.0 Authorized\r\n");
        ConnectionMock connection = getConnection(stringBuilder);
        connection.getSession().setEhloAuth(Arrays.asList("login", "plain"));
        connection.getSession().setAuthLoginCombined(true);

        ClientAuth auth = new ClientAuthMock();
        boolean process = auth.process(connection);

        assertTrue(process);

        connection.parseLines();
        assertEquals("AUTH LOGIN dG9ueUBleGFtcGxlLmNvbQ== c3Rhcms=\r\n", connection.getLine(1));
        assertEquals("c3Rhcms=\r\n", connection.getLine(2));

        assertEquals(1, connection.getSession().getSessionTransactionList().getTransactions().size());
        assertEquals("235 2.7.0 Authorized", connection.getSession().getSessionTransactionList().getLast("AUTH").getResponse());
        assertFalse(connection.getSession().getSessionTransactionList().getLast("AUTH").isError());
    }

    @Test
    void loginCredentialsAreLoggedMasked() throws IOException {
        StringBuilder stringBuilder = new StringBuilder()
                .append("334 UGFzc3dvcmQ6\r\n")
                .append("235 2.7.0 Authorized\r\n");
        ConnectionMock connection = getConnection(stringBuilder);
        connection.getSession().setEhloAuth(Arrays.asList("login", "plain"));

        try (LogCapture capture = new LogCapture(SmtpFoundation.class)) {
            assertTrue(new ClientAuthMock().process(connection));

            String log = capture.getLog();
            assertTrue(log.contains(">> AUTH LOGIN ****"), log);
            assertTrue(log.contains(">> ****"), log);
            assertFalse(log.contains("dG9ueUBleGFtcGxlLmNvbQ=="), log);
            assertFalse(log.contains("c3Rhcms="), log);
        }
    }

    @ParameterizedTest
    @CsvSource({
            "login, false, '334 UGFzc3dvcmQ6', AUTH LOGIN ****",
            "login, true, '334 UGFzc3dvcmQ6', AUTH LOGIN ****",
            "plain, false, '', AUTH PLAIN ****",
            "digest-md5, false, '334 cmVhbG09IiIsbm9uY2U9IkdySWZncEw5TGFCbUlZSzEyNnMwZGc9PSIscW9wPSJhdXRoIixjaGFyc2V0PSJ1dGYtOCIsYWxnb3JpdGhtPSJtZDUtc2VzcyI=\r\n"
                    + "334 cnNwYXV0aD1mOTdhNjllZjI0M2I0ZjY3MDY2ZTRhNmI3ZDMyYzg5NQ==', /****"
    })
    void serializedSessionHasNoCredentials(String mechanism, boolean combined, String challenges, String payload)
            throws IOException {
        StringBuilder stringBuilder = new StringBuilder();
        if (!challenges.isEmpty()) {
            stringBuilder.append(challenges).append("\r\n");
        }
        stringBuilder.append("235 2.7.0 Authorized\r\n");
        ConnectionMock connection = getConnection(stringBuilder);
        connection.getSession().setEhloAuth(Collections.singletonList(mechanism));
        connection.getSession().setAuthLoginCombined(combined);

        assertTrue(new ClientAuthMock().process(connection));
        String recorded = connection.getSession().getSessionTransactionList().getLast("AUTH").getPayload();
        assertTrue(recorded.endsWith(payload), recorded);

        String json = ApiEndpointUtils.getGson().toJson(connection.getSession());
        assertTrue(json.contains("\"AUTH\""), json);
        assertFalse(json.contains("dG9ueUBleGFtcGxlLmNvbQ"), json); // tony@example.com, alone or in PLAIN
        assertFalse(json.contains("c3Rhcms"), json); // stark
        assertFalse(json.contains("AHN0YXJr"), json); // \0stark, the end of the PLAIN payload
        assertFalse(json.contains("dXNlcm5hbWU9"), json); // username=, the start of the DIGEST-MD5 response
    }

    @Test
    void processLoginFalse() throws IOException {
        StringBuilder stringBuilder = new StringBuilder()
                .append("535 5.7.1 Unauthorized\r\n");
        ConnectionMock connection = getConnection(stringBuilder);
        connection.getSession().setEhloAuth(Arrays.asList("login", "plain"));
        connection.getSession().setAuthLoginCombined(true);

        ClientAuth auth = new ClientAuthMock();
        boolean process = auth.process(connection);

        assertFalse(process);

        connection.parseLines();
        assertEquals("AUTH LOGIN dG9ueUBleGFtcGxlLmNvbQ== c3Rhcms=\r\n", connection.getLine(1));

        assertEquals(1, connection.getSession().getSessionTransactionList().getTransactions().size());
        assertEquals("535 5.7.1 Unauthorized", connection.getSession().getSessionTransactionList().getLast("AUTH").getResponse());
        assertTrue(connection.getSession().getSessionTransactionList().getLast("AUTH").isError());
    }


    @Test
    void processLoginCombinedRetry() throws IOException {
        StringBuilder stringBuilder = new StringBuilder()
                .append("555 5.5.2 Syntax error\r\n")
                .append("334 UGFzc3dvcmQ6\r\n")
                .append("235 2.7.0 Authorized\r\n");
        ConnectionMock connection = getConnection(stringBuilder);
        connection.getSession().setEhloAuth(Arrays.asList("login", "plain"));
        connection.getSession().setAuthLoginCombined(true);
        connection.getSession().setAuthLoginRetry(true);

        ClientAuth auth = new ClientAuthMock();
        boolean process = auth.process(connection);

        assertTrue(process);

        connection.parseLines();
        assertEquals("AUTH LOGIN dG9ueUBleGFtcGxlLmNvbQ== c3Rhcms=\r\n", connection.getLine(1));

        assertEquals(1, connection.getSession().getSessionTransactionList().getTransactions().size());
        assertEquals("235 2.7.0 Authorized", connection.getSession().getSessionTransactionList().getLast("AUTH").getResponse());
        assertFalse(connection.getSession().getSessionTransactionList().getLast("AUTH").isError());
    }

    @Test
    void processPlain() throws IOException {
        StringBuilder stringBuilder = new StringBuilder()
                .append("235 2.7.0 Authorized\r\n");
        ConnectionMock connection = getConnection(stringBuilder);
        connection.getSession().setEhloAuth(Collections.singletonList("plain"));

        ClientAuth auth = new ClientAuthMock();
        boolean process = auth.process(connection);

        assertTrue(process);

        connection.parseLines();
        assertEquals("AUTH PLAIN dG9ueUBleGFtcGxlLmNvbQB0b255QGV4YW1wbGUuY29tAHN0YXJr\r\n", connection.getLine(1));

        assertEquals(1, connection.getSession().getSessionTransactionList().getTransactions().size());
        assertEquals("235 2.7.0 Authorized", connection.getSession().getSessionTransactionList().getLast("AUTH").getResponse());
        assertFalse(connection.getSession().getSessionTransactionList().getLast("AUTH").isError());
    }

    @Test
    void processPlainFalse() throws IOException {
        StringBuilder stringBuilder = new StringBuilder()
                .append("535 5.7.1 Unauthorized\r\n");
        ConnectionMock connection = getConnection(stringBuilder);
        connection.getSession().setEhloAuth(Collections.singletonList("plain"));

        ClientAuth auth = new ClientAuthMock();
        boolean process = auth.process(connection);

        assertFalse(process);

        connection.parseLines();
        assertEquals("AUTH PLAIN dG9ueUBleGFtcGxlLmNvbQB0b255QGV4YW1wbGUuY29tAHN0YXJr\r\n", connection.getLine(1));

        assertEquals(1, connection.getSession().getSessionTransactionList().getTransactions().size());
        assertEquals("535 5.7.1 Unauthorized", connection.getSession().getSessionTransactionList().getLast("AUTH").getResponse());
        assertTrue(connection.getSession().getSessionTransactionList().getLast("AUTH").isError());
    }
}
