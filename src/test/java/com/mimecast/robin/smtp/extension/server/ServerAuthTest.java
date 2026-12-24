package com.mimecast.robin.smtp.extension.server;

import com.mimecast.robin.main.Foundation;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.config.ConfigLoader;
import com.mimecast.robin.auth.SqlAuthManager;
import com.zaxxer.hikari.HikariDataSource;
import com.mimecast.robin.smtp.SmtpResponses;
import com.mimecast.robin.smtp.connection.ConnectionMock;
import com.mimecast.robin.smtp.connection.LogCapture;
import com.mimecast.robin.smtp.connection.SmtpFoundation;
import com.mimecast.robin.smtp.session.EmailDirection;
import com.mimecast.robin.smtp.verb.Verb;
import com.mimecast.robin.smtp.security.SubmissionLimits;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import javax.naming.ConfigurationException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.lang.reflect.Proxy;
import java.sql.ParameterMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
class ServerAuthTest {
    private final Logger auditLogger = (Logger) LogManager.getLogger("com.mimecast.robin.audit");
    private final CapturingAppender audit = new CapturingAppender();
    private Level previousLevel;

    @BeforeAll
    static void before() throws ConfigurationException {
        Foundation.init("src/test/resources/cfg/");
    }

    @BeforeEach
    void captureAudit() throws Exception {
        ConfigLoader.load("src/test/resources/cfg/");
        previousLevel = auditLogger.getLevel();
        audit.start();
        auditLogger.addAppender(audit);
        auditLogger.setLevel(Level.INFO);
    }

    @AfterEach
    void restoreAudit() throws Exception {
        auditLogger.removeAppender(audit);
        auditLogger.setLevel(previousLevel);
        audit.stop();
        ConfigLoader.load("src/test/resources/cfg/");
    }

    @Test
    void getAdvert() {
        ServerAuth auth = new ServerAuth();
        assertEquals("AUTH PLAIN LOGIN", auth.getAdvert());
    }

    @Test
    void processAuthNone() throws IOException {
        StringBuilder stringBuilder = new StringBuilder();
        ConnectionMock connection = new ConnectionMock(stringBuilder);
        connection.getSession().setSecurePort(true);
        connection.getSession().setStartTls(true);

        Verb verb = new Verb("AUTH");

        ServerAuth auth = new ServerAuth();
        boolean process = auth.process(connection, verb);

        assertFalse(process);

        connection.parseLines();
        assertEquals(SmtpResponses.UNRECOGNIZED_AUTH_504 + "\r\n", connection.getLine(1));
    }

    @Test
    void processAuthUnknown() throws IOException {
        StringBuilder stringBuilder = new StringBuilder();
        ConnectionMock connection = new ConnectionMock(stringBuilder);
        connection.getSession().setSecurePort(true);
        connection.getSession().setStartTls(true);

        Verb verb = new Verb("AUTH DIGEST-MD5");

        ServerAuth auth = new ServerAuth();
        boolean process = auth.process(connection, verb);

        assertFalse(process);

        connection.parseLines();
        assertTrue(connection.getLine(1).startsWith(SmtpResponses.UNKNOWN_MAILBOX_550.replace("[%s]", "")));
    }

    @Test
    void processAuthPlainTrue() throws IOException {
        StringBuilder stringBuilder = new StringBuilder();
        stringBuilder.append("dG9ueUBleGFtcGxlLmNvbQB0b255QGV4YW1wbGUuY29tAHN0YXJr\r\n");
        ConnectionMock connection = new ConnectionMock(stringBuilder);
        connection.getSession().setSecurePort(true);
        connection.getSession().setStartTls(true);

        Verb verb = new Verb("AUTH PLAIN");

        ServerAuth auth = new ServerAuth();
        boolean process = auth.process(connection, verb);

        assertTrue(process);
        assertTrue(connection.getSession().isAuth());
        assertEquals("tony@example.com", connection.getSession().getUsername());
        assertEquals("stark", connection.getSession().getPassword());

        connection.parseLines();
        assertEquals(SmtpResponses.AUTH_PAYLOAD_334 + "\r\n", connection.getLine(1));
        assertEquals(SmtpResponses.AUTH_SUCCESS_235 + "\r\n", connection.getLine(2));
        assertTrue(connection.getSession().isAuth());
        assertEquals("tony@example.com", connection.getSession().getUsername());
        assertEquals("stark", connection.getSession().getPassword());
    }

    @Test
    void processAuthPlainFalse() throws IOException {
        StringBuilder stringBuilder = new StringBuilder();
        stringBuilder.append("AHVsdHJvbkBleGFtcGxlLmNvbQBzYXZlVGhlSHVtYW5z\r\n");
        ConnectionMock connection = new ConnectionMock(stringBuilder);
        connection.getSession().setSecurePort(true);
        connection.getSession().setStartTls(true);

        Verb verb = new Verb("AUTH PLAIN");

        ServerAuth auth = new ServerAuth();
        boolean process = auth.process(connection, verb);

        assertFalse(process);
        assertFalse(connection.getSession().isAuth());
        assertEquals("ultron@example.com", connection.getSession().getUsername());
        assertEquals("saveTheHumans", connection.getSession().getPassword());

        connection.parseLines();
        assertEquals(SmtpResponses.AUTH_PAYLOAD_334 + "\r\n", connection.getLine(1));
        assertEquals(SmtpResponses.AUTH_FAILED_535 + "\r\n", connection.getLine(2));
    }

    @Test
    void processAuthPlainOneStep() throws IOException {
        StringBuilder stringBuilder = new StringBuilder();
        ConnectionMock connection = new ConnectionMock(stringBuilder);
        connection.getSession().setSecurePort(true);
        connection.getSession().setStartTls(true);

        Verb verb = new Verb("AUTH PLAIN AHVsdHJvbkBleGFtcGxlLmNvbQBzYXZlVGhlSHVtYW5z");

        ServerAuth auth = new ServerAuth();
        boolean process = auth.process(connection, verb);

        assertFalse(process);
        assertFalse(connection.getSession().isAuth());

        connection.parseLines();
        assertEquals(SmtpResponses.AUTH_FAILED_535 + "\r\n", connection.getLine(1));
    }

    @Test
    void processAuthPlainExtension() throws IOException {
        StringBuilder stringBuilder = new StringBuilder();
        stringBuilder.append("TUFJTA==\r\n");
        ConnectionMock connection = new ConnectionMock(stringBuilder);
        connection.getSession().setSecurePort(true);
        connection.getSession().setStartTls(true);

        Verb verb = new Verb("AUTH PLAIN");

        ServerAuth auth = new ServerAuth();
        boolean process = auth.process(connection, verb);

        assertFalse(process);
        assertFalse(connection.getSession().isAuth());

        connection.parseLines();
        assertEquals(SmtpResponses.AUTH_PAYLOAD_334 + "\r\n", connection.getLine(1));
        assertEquals(SmtpResponses.AUTH_FAILED_535 + "\r\n", connection.getLine(2));
    }

    @Test
    void inlinePlainAuthenticatesAndCannotSwitchAnAuthenticatedPrincipal() throws IOException {
        ConnectionMock connection = new ConnectionMock(new StringBuilder());
        connection.getSession().setSecurePort(true).setStartTls(true);
        String payload = java.util.Base64.getEncoder().encodeToString(
                "\u0000tony@example.com\u0000stark".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        assertTrue(new ServerAuth().process(connection, new Verb("AUTH PLAIN " + payload)));
        assertEquals("tony@example.com", connection.getSession().getUsername());
        assertFalse(new ServerAuth().process(connection,
                new Verb("AUTH PLAIN AHVsdHJvbkBleGFtcGxlLmNvbQBzYXZlVGhlSHVtYW5z")));
        assertEquals("tony@example.com", connection.getSession().getUsername());
        assertTrue(connection.getSession().isAuth());
        assertTrue(connection.getOutput().contains("503 5.5.1 Already authenticated"));
    }

    @Test
    void malformedPlainCannotReuseEarlierUnverifiedCredentials() throws IOException {
        ConnectionMock connection = new ConnectionMock(new StringBuilder());
        connection.getSession().setSecurePort(true).setStartTls(true)
                .setUsername("tony@example.com").setPassword("stark");

        assertFalse(new ServerAuth().process(connection, new Verb("AUTH PLAIN not-base64!")));
        assertFalse(connection.getSession().isAuth());
        assertEquals("", connection.getSession().getUsername());
    }

    @Test
    void processAuthLoginOneStep() throws IOException {
        StringBuilder stringBuilder = new StringBuilder();
        stringBuilder.append("c3Rhcms=\r\n");
        ConnectionMock connection = new ConnectionMock(stringBuilder);
        connection.getSession().setDirection(EmailDirection.OUTBOUND);
        connection.getSession().setStartTls(true);

        Verb verb = new Verb("AUTH LOGIN dG9ueUBleGFtcGxlLmNvbQ==");

        ServerAuth auth = new ServerAuth();
        boolean process = auth.process(connection, verb);

        assertTrue(process);
        assertTrue(connection.getSession().isAuth());
        assertEquals("tony@example.com", connection.getSession().getUsername());
        assertEquals("stark", connection.getSession().getPassword());

        connection.parseLines();
        assertEquals(SmtpResponses.AUTH_PASSWORD_334 + "\r\n", connection.getLine(1));
        assertEquals(SmtpResponses.AUTH_SUCCESS_235 + "\r\n", connection.getLine(2));
        assertTrue(connection.getSession().isAuth());
        assertEquals("tony@example.com", connection.getSession().getUsername());
        assertEquals("stark", connection.getSession().getPassword());
    }

    @Test
    void processAuthLoginTwoStep() throws IOException {
        StringBuilder stringBuilder = new StringBuilder();
        stringBuilder.append("dG9ueUBleGFtcGxlLmNvbQ==\r\n");
        stringBuilder.append("c3Rhcms=\r\n");
        ConnectionMock connection = new ConnectionMock(stringBuilder);
        connection.getSession().setDirection(EmailDirection.OUTBOUND);
        connection.getSession().setStartTls(true);

        Verb verb = new Verb("AUTH LOGIN");

        ServerAuth auth = new ServerAuth();
        boolean process = auth.process(connection, verb);

        assertTrue(process);
        assertTrue(connection.getSession().isAuth());
        assertEquals("tony@example.com", connection.getSession().getUsername());
        assertEquals("stark", connection.getSession().getPassword());

        connection.parseLines();
        assertEquals(SmtpResponses.AUTH_USERNAME_334 + "\r\n", connection.getLine(1));
        assertEquals(SmtpResponses.AUTH_PASSWORD_334 + "\r\n", connection.getLine(2));
        assertEquals(SmtpResponses.AUTH_SUCCESS_235 + "\r\n", connection.getLine(3));
        assertTrue(connection.getSession().isAuth());
        assertEquals("tony@example.com", connection.getSession().getUsername());
        assertEquals("stark", connection.getSession().getPassword());
    }

    @Test
    void authPayloadLinesAreLoggedMasked() throws IOException {
        ConnectionMock connection = new ConnectionMock(new StringBuilder("dG9ueUBleGFtcGxlLmNvbQ==\r\nc3Rhcms=\r\n"));
        connection.getSession().setDirection(EmailDirection.OUTBOUND);
        connection.getSession().setStartTls(true);

        try (LogCapture capture = new LogCapture(SmtpFoundation.class)) {
            assertTrue(new ServerAuth().process(connection, new Verb("AUTH LOGIN")));

            String log = capture.getLog();
            assertTrue(log.contains("<< ****"), log);
            assertFalse(log.contains("dG9ueUBleGFtcGxlLmNvbQ=="), log);
            assertFalse(log.contains("c3Rhcms="), log);
        }
    }

    @Test
    void aLoginNameOrPasswordThatIsAlsoACommandIsNotTakenForOne() throws IOException {
        // "mail" and "quit" in Base64.
        ConnectionMock connection = new ConnectionMock(new StringBuilder("bWFpbA==\r\ncXVpdA==\r\n"));
        connection.getSession().setDirection(EmailDirection.OUTBOUND);
        connection.getSession().setStartTls(true);

        new ServerAuth().process(connection, new Verb("AUTH LOGIN"));

        assertEquals("mail", connection.getSession().getUsername());
        assertEquals("quit", connection.getSession().getPassword());
    }

    @Test
    void processAuthLoginExtension() throws IOException {
        StringBuilder stringBuilder = new StringBuilder();
        stringBuilder.append("QUIT\r\n");
        ConnectionMock connection = new ConnectionMock(stringBuilder);
        connection.getSession().setDirection(EmailDirection.OUTBOUND);
        connection.getSession().setStartTls(true);

        Verb verb = new Verb("AUTH LOGIN");

        ServerAuth auth = new ServerAuth();
        boolean process = auth.process(connection, verb);

        assertFalse(process);
        assertFalse(connection.getSession().isAuth());
        assertEquals("", connection.getSession().getUsername());
        assertEquals("", connection.getSession().getPassword());

        connection.parseLines();
        assertEquals(SmtpResponses.AUTH_USERNAME_334 + "\r\n", connection.getLine(1));
        assertTrue(connection.getLine(2).startsWith(SmtpResponses.UNKNOWN_MAILBOX_550.replace("[%s]", "")));
    }

    @Test
    void acceptedPlainAndLoginEmitOnceBeforeDisconnectWithoutCredentials() throws IOException {
        for (String mechanism : List.of("PLAIN", "LOGIN")) {
            audit.messages.clear();
            ConnectionMock connection = auditedConnection(new StringBuilder("c3Rhcms=\r\n"));
            String command = mechanism.equals("PLAIN")
                    ? "AUTH PLAIN " + plainPayload("tony@example.com", "stark")
                    : "AUTH LOGIN dG9ueUBleGFtcGxlLmNvbQ==";
            assertTrue(new ServerAuth().process(connection, new Verb(command)));
            assertEquals(1, audit.messages.size());
            String record = audit.messages.getFirst();
            assertTrue(record.contains("username=\"tony@example.com\" auth_method=" + mechanism));
            assertTrue(record.contains("remote_ip=192.0.2.1 "));
            assertFalse(record.contains("stark"));
            assertFalse(record.contains(command));
            assertFalse(new ServerAuth().process(connection, new Verb(command)));
            assertEquals(1, audit.messages.size());
        }
    }

    @Test
    void unreachableDovecotAuthIsATemporaryFailure() throws IOException {
        Config.getServer().getMap().put("dovecot", Map.of("authSocket",
                Map.of("enabled", true, "client", "target/no-such-dovecot-auth-client")));
        ConnectionMock connection = auditedConnection(new StringBuilder());

        assertFalse(new ServerAuth().process(connection,
                new Verb("AUTH PLAIN " + plainPayload("tony@example.com", "stark"))));

        assertTrue(connection.getOutput().contains("454 4.7.0"), connection.getOutput());
        assertFalse(connection.getOutput().contains(SmtpResponses.UNRECOGNIZED_AUTH_504), connection.getOutput());
        assertEquals(454, connection.getLastSmtpStatus());
    }

    @Test
    void configuredPasswordMustMatchExactly() throws IOException {
        Config.getServer().getMap().put("users", Map.of("listEnabled", true,
                "list", List.of(Map.of("name", "tony@example.com", "pass", "stark"))));
        for (String password : List.of("Stark", "star", "starkk", "")) {
            assertFalse(new ServerAuth().process(auditedConnection(new StringBuilder()),
                    new Verb("AUTH PLAIN " + plainPayload("tony@example.com", password))), password);
        }
        assertTrue(new ServerAuth().process(auditedConnection(new StringBuilder()),
                new Verb("AUTH PLAIN " + plainPayload("tony@example.com", "stark"))));
    }

    @Test
    void configuredIdentityIsAuditedWithoutCaseOrWhitespaceNormalization() throws IOException {
        String username = " Name +\"quoted\"\\=\u00e9@example.com ";
        Config.getServer().getMap().put("users", Map.of("listEnabled", true,
                "list", List.of(Map.of("name", username, "pass", "stark"))));
        ConnectionMock connection = auditedConnection(new StringBuilder());
        assertTrue(new ServerAuth().process(connection,
                new Verb("AUTH PLAIN " + plainPayload(username, "stark"))));
        assertEquals(username, connection.getSession().getUsername());
        assertEquals(1, audit.messages.size());
        String record = audit.messages.getFirst();
        assertEquals(username, new com.google.gson.Gson().fromJson(record.substring(
                record.indexOf("username=") + 9, record.indexOf(" auth_method=")), String.class));
    }

    @Test
    void failedMalformedAnonymousAndUnsecuredAuthEmitNoSuccess() throws IOException {
        ConnectionMock connection = auditedConnection(new StringBuilder());
        for (String command : List.of("AUTH", "AUTH ANONYMOUS", "AUTH PLAIN invalid!",
                "AUTH PLAIN " + plainPayload("tony@example.com", "incorrect"))) {
            assertFalse(new ServerAuth().process(connection, new Verb(command)));
        }
        connection.getSession().setStartTls(false);
        assertFalse(new ServerAuth().process(connection,
                new Verb("AUTH PLAIN " + plainPayload("tony@example.com", "stark"))));
        connection.getSmtpAuditContext().recordConnection(connection.getSession());
        assertEquals(1, audit.messages.size());
        assertTrue(audit.messages.getFirst().startsWith("event=connection_outcome "));
        assertFalse(connection.getSession().isAuth());
    }

    @Test
    void verifiedButAdmissionDeniedAuthDoesNotEmitSuccess() throws IOException {
        Config.getServer().getMap().put("submissionLimits", Map.of(
                "enabled", true, "account", Map.of("concurrentConnections", 1L)));
        ConnectionMock admitted = auditedConnection(new StringBuilder());
        ConnectionMock denied = auditedConnection(new StringBuilder());
        Verb auth = new Verb("AUTH PLAIN " + plainPayload("tony@example.com", "stark"));
        try {
            assertTrue(new ServerAuth().process(admitted, auth));
            assertEquals(1, audit.messages.size());
            assertFalse(new ServerAuth().process(denied, auth));
            assertFalse(denied.getSession().isAuth());
            assertTrue(denied.getOutput().contains("454 4.7.0"));
            assertEquals(1, audit.messages.size());
        } finally {
            SubmissionLimits.releaseConnection(admitted);
            SubmissionLimits.releaseConnection(denied);
        }
    }

    @Test
    void acceptedAuthIsRecordedEvenIfWritingTheSuccessResponseFails() {
        ConnectionMock connection = new ConnectionMock(new StringBuilder()) {
            @Override
            public void write(String response) throws IOException {
                if (SmtpResponses.AUTH_SUCCESS_235.equals(response)) {
                    throw new IOException("client disconnected");
                }
                super.write(response);
            }
        };
        connection.enableSmtpAudit("submission");
        connection.getSession().setSecurePort(true).setStartTls(true);
        assertThrows(IOException.class, () -> new ServerAuth().process(connection,
                new Verb("AUTH PLAIN " + plainPayload("tony@example.com", "stark"))));
        assertTrue(connection.getSession().isAuth());
        assertEquals(1, audit.messages.size());
        assertTrue(audit.messages.getFirst().startsWith("event=authentication_success "));
    }

    @Test
    void authFailureThrottleDoesNotRecordUnverifiedSuccess() throws IOException {
        Config.getServer().getMap().put("submissionLimits", Map.of(
                "enabled", true, "account", Map.of("authFailures", 1L)));
        ConnectionMock connection = auditedConnection(new StringBuilder());
        assertFalse(new ServerAuth().process(connection,
                new Verb("AUTH PLAIN " + plainPayload("throttled@example.test", "incorrect"))));
        assertFalse(new ServerAuth().process(connection,
                new Verb("AUTH PLAIN " + plainPayload("throttled@example.test", "correct"))));
        assertTrue(connection.getOutput().contains("454 4.7.0"));
        assertTrue(audit.messages.isEmpty());
        assertFalse(connection.getSession().isAuth());
    }

    @Test
    void sqlAuthAuditsNormalizedVerifiedIdentityButNotFailureOrUnavailableProvider() throws IOException {
        Config.getServer().getMap().put("dovecot", Map.of("userLookup", false,
                "authSql", Map.of("enabled", true, "passwordQuery", "SELECT password FROM users WHERE email=?")));
        SqlAuthManager.close();
        try (var source = new AuthDataSource()) {
            ConnectionMock unavailable = auditedConnection(new StringBuilder());
            assertFalse(new ServerAuth().process(unavailable,
                    new Verb("AUTH PLAIN " + plainPayload("tony@example.com", "stark"))));
            assertTrue(unavailable.getOutput().contains("451 "));
            assertTrue(audit.messages.isEmpty());

            SqlAuthManager.init(source);
            ConnectionMock accepted = auditedConnection(new StringBuilder());
            assertTrue(new ServerAuth().process(accepted,
                    new Verb("AUTH PLAIN " + plainPayload(" Tony@Example.COM ", "stark"))));
            assertEquals(" Tony@Example.COM ", accepted.getSession().getUsername());
            assertEquals(1, audit.messages.size());
            assertTrue(audit.messages.getFirst().contains("username=\"tony@example.com\" auth_method=PLAIN"));
            assertTrue(source.bound.contains("tony@example.com"));

            ConnectionMock failed = auditedConnection(new StringBuilder());
            assertFalse(new ServerAuth().process(failed,
                    new Verb("AUTH PLAIN " + plainPayload("tony@example.com", "incorrect"))));
            assertFalse(failed.getSession().isAuth());
            assertEquals(1, audit.messages.size());
        } finally {
            SqlAuthManager.close();
        }
    }

    @Test
    void sqlAuthAnswersATemporaryFailureWhileItsDatabaseIsDown() throws IOException {
        Config.getServer().getMap().put("dovecot", Map.of("userLookup", false,
                "authSql", Map.of("enabled", true, "passwordQuery", "SELECT password FROM users WHERE email=?")));
        SqlAuthManager.close();
        try (var source = new HikariDataSource() {
            @Override
            public java.sql.Connection getConnection() throws java.sql.SQLException {
                throw new java.sql.SQLException("database unavailable", "08006");
            }
        }) {
            SqlAuthManager.init(source);
            ConnectionMock connection = auditedConnection(new StringBuilder());
            assertFalse(new ServerAuth().process(connection,
                    new Verb("AUTH PLAIN " + plainPayload("tony@example.com", "stark"))));
            assertTrue(connection.getOutput().contains("454 4.7.0 Temporary authentication failure"), connection.getOutput());
            assertFalse(connection.getSession().isAuth());
            assertTrue(audit.messages.isEmpty());
        } finally {
            SqlAuthManager.close();
        }
    }

    private ConnectionMock auditedConnection(StringBuilder input) {
        ConnectionMock connection = new ConnectionMock(input);
        connection.enableSmtpAudit("submission");
        connection.getSession().setSecurePort(true).setStartTls(true).setFriendAddr("192.0.2.1");
        return connection;
    }

    private String plainPayload(String username, String password) {
        return java.util.Base64.getEncoder().encodeToString(
                ("\u0000" + username + "\u0000" + password).getBytes(StandardCharsets.UTF_8));
    }

    private static final class CapturingAppender extends AbstractAppender {
        private final List<String> messages = new ArrayList<>();

        private CapturingAppender() {
            super("smtp-auth-audit-test", null, null, true, Property.EMPTY_ARRAY);
        }

        @Override
        public void append(LogEvent event) {
            messages.add(event.getMessage().getFormattedMessage());
        }
    }

    private static final class AuthDataSource extends HikariDataSource {
        private final List<String> bound = new ArrayList<>();

        @Override
        public java.sql.Connection getConnection() {
            return proxy(java.sql.Connection.class, (method, args) -> {
                if (!"prepareStatement".equals(method)) return null;
                return proxy(PreparedStatement.class, (name, values) -> switch (name) {
                    case "setString" -> bound.add((String) values[1]);
                    case "getParameterMetaData" -> proxy(ParameterMetaData.class,
                            (m, a) -> "getParameterCount".equals(m) ? 1 : null);
                    case "executeQuery" -> {
                        boolean[] read = {false};
                        yield proxy(ResultSet.class, (m, a) -> switch (m) {
                            case "next" -> {
                                boolean first = !read[0];
                                read[0] = true;
                                yield first;
                            }
                            case "getString" -> "{PLAIN}stark";
                            default -> null;
                        });
                    }
                    default -> null;
                });
            });
        }

        private static <T> T proxy(Class<T> type, BiFunction<String, Object[], Object> handler) {
            return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                    (p, method, args) -> handler.apply(method.getName(), args)));
        }
    }
}
