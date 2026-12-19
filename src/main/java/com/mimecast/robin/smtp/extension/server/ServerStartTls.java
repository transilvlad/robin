package com.mimecast.robin.smtp.extension.server;

import com.mimecast.robin.config.BasicConfig;
import com.mimecast.robin.config.server.ScenarioConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.smtp.SmtpResponses;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.verb.Verb;

import java.io.IOException;
import java.util.Optional;

/**
 * STARTLS extension processor.
 */
public class ServerStartTls extends ServerProcessor {

    /**
     * STARTTLS advert.
     *
     * @return Advert string.
     */
    @Override
    public String getAdvert() {
        return Config.getServer().isStartTls() ? "STARTTLS" : "";
    }

    /**
     * STARTTLS processor.
     *
     * @param connection Connection instance.
     * @param verb       Verb instance.
     * @return Boolean.
     * @throws IOException Unable to communicate.
     */
    @Override
    @SuppressWarnings("unchecked")
    public boolean process(Connection connection, Verb verb) throws IOException {
        super.process(connection, verb);

        // TLS is not negotiated twice, nor over the implicit TLS of a secure port (RFC 3207 4.2).
        if (connection.getSession().isStartTls()) {
            connection.write(SmtpResponses.TLS_ALREADY_ACTIVE_503);
            return false;
        }

        boolean shakeHand = true;
        String handShake = String.format(SmtpResponses.READY_HANDSHAKE_220, connection.getSession().getUID());

        // ScenarioConfig response.
        Optional<ScenarioConfig> opt = connection.getScenario();
        if (opt.isPresent() && opt.get().getStarTls() != null && !opt.get().getStarTls().isEmpty()) {
            BasicConfig tls = opt.get().getStarTls();
            if (!tls.isEmpty()) {
                if (tls.hasProperty("response")) {
                    handShake = tls.getStringProperty("response");
                    shakeHand = handShake.startsWith("2");
                }

                if (tls.hasProperty("protocols")) {
                    connection.setProtocols((String[]) tls.getListProperty("protocols").toArray(new String[0]));
                }

                if (tls.hasProperty("ciphers")) {
                    connection.setCiphers((String[]) tls.getListProperty("ciphers").toArray(new String[0]));
                }
            }
        }

        // Shake hand.
        connection.write(handShake);

        if (shakeHand) {
            // A new TLS session starts over, so an open transaction is aborted (RFC 3207 4.2).
            connection.reset();
            connection.startTLS(false);
            connection.getSession().setStartTls(true);
            connection.buildStreams();
        }

        return true;
    }
}
