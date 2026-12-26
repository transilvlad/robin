package com.mimecast.robin.smtp.extension.client;

import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.connection.SmtpException;
import com.mimecast.robin.smtp.security.SecurityPolicy;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;

/**
 * STARTTLS extension processor with DANE and MTA-STS enforcement.
 * <p>Per RFC 7672 and RFC 8461, TLS is MANDATORY when DANE or MTA-STS policies are active.
 * <br>If the server doesn't advertise STARTTLS but a security policy requires it, the connection MUST fail.
 *
 * <p>TLS is also mandatory for a server configured with it, such as a relay, a proxy or an LMTP server.
 *
 * <p>Failing to get mandatory TLS is recorded as a temporary error, whatever the server answered, so the mail waits
 * for the server to be fixed.
 *
 * @see <a href="https://tools.ietf.org/html/rfc7672">RFC 7672 - DANE for SMTP</a>
 * @see <a href="https://tools.ietf.org/html/rfc8461">RFC 8461 - MTA-STS</a>
 */
public class ClientStartTls extends ClientProcessor {
    private static final Logger log = LogManager.getLogger(ClientStartTls.class);

    /**
     * STARTTLS processor with security policy enforcement.
     * <p>Enforces mandatory TLS for DANE and MTA-STS policies per RFCs.
     *
     * @param connection Connection instance.
     * @return Boolean.
     * @throws IOException Unable to communicate.
     */
    @Override
    public boolean process(Connection connection) throws IOException {
        super.process(connection);

        SecurityPolicy securityPolicy = connection.getSession().getSecurityPolicy();
        boolean tlsConfigured = connection.getSession().isTls();
        boolean tlsAdvertised = connection.getSession().isEhloTls();
        boolean tlsAlreadyActive = connection.getSession().isStartTls();

        // Check if TLS is mandatory due to security policy.
        boolean tlsMandatory = securityPolicy != null && securityPolicy.isTlsMandatory();

        if (tlsMandatory) {
            log.info("Security policy {} requires mandatory TLS for {}",
                    securityPolicy.getType(), securityPolicy.getMxHostname());
        }

        // A server configured with TLS gets nothing in clear text either, not even without credentials.
        String requirement = tlsMandatory
                ? "Security policy " + securityPolicy.getType() + " requires TLS for " + securityPolicy.getMxHostname()
                : connection.getSession().isTlsRequired()
                ? "TLS is configured for " + connection.getServer() + ":" + connection.getSession().getPort() : null;
        if (requirement != null && !tlsAdvertised && (tlsMandatory || !tlsAlreadyActive)) {
            throw failure(connection, "STARTTLS", "REQUIRED", requirement + " but the server does not offer STARTTLS");
        }

        // Proceed with STARTTLS if configured and advertised.
        if ((tlsConfigured || tlsMandatory) && tlsAdvertised && !tlsAlreadyActive) {
            String write = "STARTTLS";
            connection.write(write);

            String read = connection.read("220");

            if (requirement != null && !read.startsWith("220")) {
                throw failure(connection, write, write, requirement + " but STARTTLS was refused: "
                        + (read.isBlank() ? "no reply" : read.trim()));
            }

            connection.getSession().getSessionTransactionList().addTransaction(write, write, read, !read.startsWith("220"));
            if (!read.startsWith("220")) {
                throw new SmtpException("STARTTLS");
            }

            connection.setProtocols(connection.getSession().getProtocols());
            connection.setCiphers(connection.getSession().getCiphers());

            try {
                connection.startTLS(true);
                String tlsInfo = connection.getProtocol() + ":" + connection.getCipherSuite();

                if (securityPolicy != null) {
                    tlsInfo += " [Policy: " + securityPolicy.getType() + "]";
                }

                connection.getSession().getSessionTransactionList().addTransaction("TLS", "", tlsInfo, false);
                log.info("TLS negotiation successful: {}", tlsInfo);
            } catch (SmtpException e) {
                String message = e.getCause() != null ? e.getCause().getMessage() : e.getMessage();
                if (requirement != null) {
                    throw failure(connection, "TLS", "", requirement + " but its negotiation failed: " + message);
                }
                connection.getSession().getSessionTransactionList().addTransaction("TLS", "", message, true);
                throw e;
            }

            connection.getSession().setStartTls(true);
            connection.buildStreams();
            connection.getSession().setEhloLog("SHLO");
        }

        return true;
    }

    /**
     * Records that required TLS cannot be had, as a temporary error: a 5xx refuses TLS, not the recipients.
     *
     * @param connection Connection instance.
     * @param command    Command that failed.
     * @param payload    Payload to record.
     * @param reason     What requires TLS and why there is none.
     * @return Exception to end the delivery with.
     */
    private static SmtpException failure(Connection connection, String command, String payload, String reason) {
        String error = "451 4.7.4 " + reason;
        log.error(error);
        connection.getSession().getSessionTransactionList().addTransaction(command, payload, error, true);
        return new SmtpException(error);
    }
}
