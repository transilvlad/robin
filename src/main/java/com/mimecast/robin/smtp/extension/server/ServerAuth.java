package com.mimecast.robin.smtp.extension.server;

import com.mimecast.robin.auth.SqlAuthManager;
import com.mimecast.robin.config.server.UserConfig;
import com.mimecast.robin.endpoints.HttpAuth;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Extensions;
import com.mimecast.robin.sasl.DovecotSaslAuthNative;
import com.mimecast.robin.sasl.SqlAuthProvider;
import com.mimecast.robin.sasl.SqlUserLookup;
import com.mimecast.robin.smtp.SmtpResponses;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.session.EmailDirection;
import com.mimecast.robin.smtp.verb.AuthVerb;
import com.mimecast.robin.smtp.verb.Verb;
import com.mimecast.robin.smtp.security.SubmissionLimits;
import org.apache.commons.codec.binary.Base64;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * AUTH extension processor.
 * TODO Implement DIGEST-MD5 support.
 */
public class ServerAuth extends ServerProcessor {

    /**
     * Advert getter.
     *
     * @return Advert string.
     */
    @Override
    public String getAdvert() {
        return Config.getServer().isAuth() ? "AUTH PLAIN LOGIN" : "";
    }

    /**
     * AUTH processor.
     *
     * @param connection Connection instance.
     * @param verb       Verb instance.
     * @return Boolean.
     * @throws IOException Unable to communicate.
     */
    @Override
    public boolean process(Connection connection, Verb verb) throws IOException {
        super.process(connection, verb);

        // Check if port is inbound and secure or submission.
        if (connection.getSession().isInbound() && !connection.getSession().isSecurePort()) {
            connection.write(SmtpResponses.AUTH_NOT_SUPPORTED_538);
            return false;
        }

        // Check if connection is secure.
        if (!connection.getSession().isStartTls()) {
            connection.write(SmtpResponses.CONNECTION_NOT_SECURED_538);
            return false;
        }
        if (connection.getSession().isAuth()) {
            connection.write("503 5.5.1 Already authenticated");
            return false;
        }
        connection.getSession().setUsername("").setPassword("");

        // Process authentication.
        AuthVerb authVerb = new AuthVerb(verb);
        if (verb.getCount() > 1) {
            switch (authVerb.getType()) {
                case "PLAIN":
                    if (!processAuthPlain(verb)) {
                        return SubmissionLimits.authenticationFailed(connection);
                    }
                    break;

                case "LOGIN":
                    processAuthLogin(verb);
                    break;

                default:
                    break;
            }

            // Get available users for authentication.
            if (!connection.getSession().getUsername().isEmpty()) {
                if (!SubmissionLimits.allowAuthentication(connection, false)) return false;
                // Check if users are enabled in configuration and try and authenticate if so.
                if (Config.getServer().getDovecot().isAuthSqlEnabled()) {
                    SqlAuthProvider sqlAuth = SqlAuthManager.getAuthProvider();
                    if (sqlAuth == null) {
                        log.error("SQL auth requested but SqlAuthManager not initialized");
                        connection.write(String.format(SmtpResponses.INTERNAL_ERROR_451, connection.getSession().getUID()));
                        return false;
                    }
                    try {
                        if (sqlAuth.authenticate(connection.getSession().getUsername(), connection.getSession().getPassword())) {
                            return acceptAuthentication(connection, authVerb.getType(),
                                    SqlUserLookup.normalize(connection.getSession().getUsername()));
                        } else {
                            return SubmissionLimits.authenticationFailed(connection);
                        }
                    } catch (Exception e) {
                        SqlAuthManager.logUnavailable(e);
                        connection.write(String.format(SmtpResponses.AUTH_TEMPORARY_FAILURE_454, connection.getSession().getUID()));
                        return false;
                    }
                } else if (Config.getServer().getDovecot().isAuthSocketEnabled()) {
                    try (DovecotSaslAuthNative dovecotSaslAuthNative = new DovecotSaslAuthNative(Path.of(Config.getServer().getDovecot().getAuthSocket().getClient()))) {
                        // Attempt to authenticate against Dovecot.
                        if (dovecotSaslAuthNative.authenticate(
                                authVerb.getType(),
                                connection.getSession().isStartTls(),
                                connection.getSession().getUsername(),
                                connection.getSession().getPassword(),
                                "smtp",
                                connection.getSession().getAddr(),
                                connection.getSession().getFriendAddr()
                        )) {
                            return acceptAuthentication(connection, authVerb.getType(),
                                    connection.getSession().getUsername());
                        } else {
                            return SubmissionLimits.authenticationFailed(connection);
                        }
                    } catch (Exception e) {
                        // An unreachable backend is a temporary failure, not a refused AUTH.
                        log.error("Dovecot authentication error: {}", e.getMessage());
                        connection.write(String.format(SmtpResponses.AUTH_TEMPORARY_FAILURE_454, connection.getSession().getUID()));
                        return false;
                    }
                } else if (Config.getServer().getUsers().isListEnabled()) {
                    // Scenario response.
                    Optional<UserConfig> opt = Config.getServer().getUsers().getUser(connection.getSession().getUsername());
                    if (opt.isPresent() && HttpAuth.secretEquals(connection.getSession().getPassword(), opt.get().getPass())) {
                        return acceptAuthentication(connection, authVerb.getType(), opt.get().getName());
                    } else {
                        return SubmissionLimits.authenticationFailed(connection);
                    }
                } else {
                    connection.write(String.format(SmtpResponses.UNKNOWN_MAILBOX_550, connection.getSession().getUID()));
                    return false;
                }
            } else {
                connection.write(String.format(SmtpResponses.UNKNOWN_MAILBOX_550, connection.getSession().getUID()));
                return false;
            }
        }

        connection.write(SmtpResponses.UNRECOGNIZED_AUTH_504);
        return false;
    }

    private boolean acceptAuthentication(Connection connection, String authMethod, String username) throws IOException {
        if (!SubmissionLimits.allowAuthentication(connection, true)) return false;
        connection.getSession().setAuth(true);
        connection.getSession().setDirection(EmailDirection.OUTBOUND);
        if (connection.getSmtpAuditContext() != null) {
            connection.getSmtpAuditContext().recordAuthenticationSuccess(connection.getSession(), username, authMethod);
        }
        connection.write(SmtpResponses.AUTH_SUCCESS_235);
        return true;
    }

    /**
     * Process auth plain.
     *
     * @param verb Verb instance.
     * @throws IOException Unable to communicate.
     */
    private boolean processAuthPlain(Verb verb) throws IOException {
        String auth;

        if (verb.getCount() == 2) {
            connection.write(SmtpResponses.AUTH_PAYLOAD_334); // Payload:

            auth = connection.readCommand(true);
            if (isCommand(auth)) return false;
        } else if (verb.getCount() == 3) {
            auth = verb.getPart(2);
        } else {
            return false;
        }
        try {
            String decoded = new String(java.util.Base64.getDecoder().decode(auth.trim()), StandardCharsets.UTF_8);
            String[] parts = decoded.split("\u0000", -1);
            if (parts.length != 3 || (!parts[0].isEmpty() && !parts[0].equals(parts[1]))) {
                return false;
            }
            connection.getSession().setUsername(parts[1]).setPassword(parts[2]);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * Process auth login.
     *
     * @param verb Verb instance.
     * @throws IOException Unable to communicate.
     */
    private void processAuthLogin(Verb verb) throws IOException {
        String user;
        String pass;

        if (verb.getCount() > 2) {
            user = new String(Base64.decodeBase64(verb.getPart(2)));
            connection.write(SmtpResponses.AUTH_PASSWORD_334); // Password:

            pass = connection.readCommand(true);
            if (isCommand(pass)) return;
            pass = new String(Base64.decodeBase64(pass));
        } else {
            connection.write(SmtpResponses.AUTH_USERNAME_334); // Username:
            user = connection.readCommand(true);
            if (isCommand(user)) return;
            user = new String(Base64.decodeBase64(user));

            connection.write(SmtpResponses.AUTH_PASSWORD_334); // Password:
            pass = connection.readCommand(true);
            if (isCommand(pass)) return;
            pass = new String(Base64.decodeBase64(pass));
        }

        connection.getSession().setUsername(user);
        connection.getSession().setPassword(pass);
    }

    /**
     * Failsafe to catch unexpected commands: tells whether a client sent one where a credential was
     * asked for. It is the line as sent that is checked, as a name or password may read as a command
     * once decoded.
     */
    private static boolean isCommand(String line) {
        return Extensions.isExtension(line.strip());
    }
}
