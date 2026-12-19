package com.mimecast.robin.queue.bounce;

import com.mimecast.robin.main.Config;
import com.mimecast.robin.queue.RelaySession;
import com.mimecast.robin.smtp.MessageEnvelope;

import java.util.List;

/**
 * Bounce message generator.
 */
public class BounceGenerator {

    // Relay session instance.
    private final RelaySession relaySession;
    private final MessageEnvelope envelope;

    /**
     * Constructs a new instance of BounceGenerator with given RelaySession instance.
     * @param relaySession RelaySession instance.
     */
    public BounceGenerator(RelaySession relaySession) {
        this.relaySession = relaySession;
        this.envelope = null;
    }

    public BounceGenerator(RelaySession relaySession, MessageEnvelope envelope) {
        this.relaySession = relaySession;
        this.envelope = java.util.Objects.requireNonNull(envelope);
    }

    /**
     * Generates the bounce text/plain part based on the relay session details.
     *
     * @param recipient Recipient email address.
     * @return String.
     */
    public String generatePlainText(String recipient) {
        return generatePlainText(List.of(recipient));
    }

    /**
     * Generates the bounce text/plain part for recipients of one envelope.
     *
     * @param recipients Recipient email addresses.
     * @return String.
     */
    public String generatePlainText(List<String> recipients) {
        StringBuilder text = new StringBuilder("The original message was received at ")
                .append(relaySession.getSession().getDate()).append("\r\n")
                .append("from ").append(relaySession.getSession().getFriendRdns())
                .append(" [").append(relaySession.getSession().getFriendAddr()).append("]\r\n")
                .append("\r\n")
                .append("   ----- The following addresses had permanent fatal errors -----\r\n");
        for (String recipient : recipients) {
            text.append("From: <").append(originalEnvelope(recipient).getMail()).append(">\r\n")
                    .append("To: <").append(recipient).append(">\r\n")
                    .append("    (reason: ").append(rejection(recipient)).append(")\r\n");
        }
        return text.toString();
    }

    /**
     * Generates the bounce message/status part based on the relay session details.
     *
     * @param recipient Recipient email address.
     * @return String.
     */
    public String generateDeliveryStatus(String recipient) {
        return generateDeliveryStatus(List.of(recipient));
    }

    /**
     * Generates the bounce message/status part for recipients of one envelope: the message's
     * fields, then each recipient's, after an empty line (RFC 3464 section 2.1).
     *
     * @param recipients Recipient email addresses.
     * @return String.
     */
    public String generateDeliveryStatus(List<String> recipients) {
        StringBuilder status = new StringBuilder("Reporting-MTA: dns; ")
                .append(Config.getServer().getHostname()).append("\r\n")
                .append("Received-From-MTA: DNS; ").append(relaySession.getSession().getFriendRdns()).append("\r\n")
                .append("Arrival-Date: ").append(relaySession.getSession().getDate()).append("\r\n");
        for (String recipient : recipients) {
            status.append("\r\n")
                    .append("Final-Recipient: RFC822; ").append(recipient).append("\r\n")
                    .append("Action: failed\r\n")
                    .append("Status: ").append(deliveryStatus(recipient)).append("\r\n")
                    .append("Remote-MTA: DNS; [").append(relaySession.getSession().getFriendAddr()).append("]\r\n")
                    .append("Diagnostic-Code: SMTP; ").append(rejection(recipient)).append("\r\n")
                    .append("Last-Attempt-Date: ").append(relaySession.getLastRetryDate()).append("\r\n");
        }
        return status.toString();
    }

    private MessageEnvelope originalEnvelope(String recipient) {
        if (envelope != null) return envelope;
        return relaySession.getSession().getEnvelopes().stream()
                .filter(envelope -> envelope.getRcpts() != null && envelope.getRcpts().contains(recipient))
                .findFirst().orElseGet(() -> relaySession.getSession().getEnvelopes().getLast());
    }

    private String rejection(String recipient) {
        return relaySession.getRejection(originalEnvelope(recipient), recipient);
    }

    private String deliveryStatus(String recipient) {
        String rejection = rejection(recipient);
        var enhanced = java.util.regex.Pattern.compile("\\b5\\.\\d{1,3}\\.\\d{1,3}\\b").matcher(rejection);
        if (enhanced.find()) {
            return enhanced.group();
        }
        return rejection.startsWith("4") ? "5.4.7" : "5.0.0";
    }
}
