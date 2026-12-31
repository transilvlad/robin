package com.mimecast.robin.storage;

import com.mimecast.robin.config.S3Config;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.session.EmailDirection;
import com.mimecast.robin.smtp.session.Session;
import com.mimecast.robin.smtp.transaction.EnvelopeTransactionList;
import com.mimecast.robin.storage.s3.S3Client;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Stores messages in an S3 compatible store, for the storage processor and for the relay queue.
 */
public class S3Delivery {
    private static final Logger log = LogManager.getLogger(S3Delivery.class);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy/MM/dd");
    // Longest list of recipients kept as metadata: stores limit all user metadata of an object to 2 KB.
    private static final int MAX_RECIPIENTS_LENGTH = 1024;

    private final S3Client client;

    public S3Delivery() {
        this(new S3Client());
    }

    S3Delivery(S3Client client) {
        this.client = client;
    }

    /**
     * Names the object of a message: prefix, day received, session and number of the message in it.
     *
     * @param config   S3 configuration.
     * @param session  Session the message was received in.
     * @param envelope Number of the message in its session, from 1.
     * @return Object key.
     */
    public static String key(S3Config config, Session session, int envelope) {
        String uid = session.getUID() == null ? "" : session.getUID().replaceAll("[^0-9A-Za-z._-]", "_");
        return config.getKeyPrefix() + DAY.format(LocalDate.now(ZoneOffset.UTC)) + "/" + uid + "-" + envelope + ".eml";
    }

    /**
     * Stores the envelopes of a queued session, and records for each whether it was stored as the relay queue reads it.
     *
     * @param session Session of the delivery.
     * @param key     Object key of the first envelope.
     * @return True if every envelope was stored.
     */
    public boolean deliver(Session session, String key) {
        if (session == null || session.getEnvelopes().isEmpty()) {
            return false;
        }

        session.getSessionTransactionList().clear();
        boolean stored = true;
        int index = 0;
        for (MessageEnvelope envelope : session.getEnvelopes()) {
            EnvelopeTransactionList transactions = new EnvelopeTransactionList();
            session.getSessionTransactionList().addEnvelope(transactions);
            transactions.addTransaction("MAIL", "FROM:<" + (envelope.getMail() != null ? envelope.getMail() : "") + ">",
                    "250 2.1.0 Sender OK");
            String envelopeKey = index++ == 0 ? key : key + "-" + index;
            try {
                store(envelope, envelopeKey, session.getDirection());
                transactions.addTransaction("DATA", "250 2.0.0 Message stored in S3");
            } catch (IOException | RuntimeException e) {
                // Without an error the queue takes the message as stored.
                String response = "451 4.3.0 S3 storage failed: " + e.getMessage();
                for (String recipient : envelope.getRcpts()) {
                    transactions.addTransaction("RCPT", "TO:<" + recipient + ">", response, true);
                }
                transactions.addTransaction("DATA", response, true);
                log.warn("S3 storage failed for key={} uid={}: {}", envelopeKey, session.getUID(), e.getMessage());
                stored = false;
            }
        }
        return stored;
    }

    /**
     * Stores one message.
     *
     * @param envelope  Envelope of the message.
     * @param key       Object key.
     * @param direction Direction of the message or null.
     * @throws IOException If the message cannot be read or the store did not take it.
     */
    public void store(MessageEnvelope envelope, String key, EmailDirection direction) throws IOException {
        S3Config config = Config.getServer().getS3();
        if (key == null || key.isBlank()) {
            throw new IOException("no object key");
        }
        Map<String, String> metadata = config.isEnvelopeMetadata() ? metadata(envelope, direction) : Map.of();

        String file = envelope.getFile();
        if (file != null && !file.isBlank() && Files.isRegularFile(Path.of(file))) {
            client.put(config, key, Path.of(file), metadata);
        } else if (envelope.hasMessageSource()) {
            client.put(config, key, envelope.readMessageBytes(), metadata);
        } else {
            throw new IOException("no message to read");
        }
        log.info("Stored message in S3: bucket={} key={}", config.getBucket(), key);
    }

    /**
     * Gets the envelope as object metadata, which the message itself does not hold: blind copies have no header.
     */
    static Map<String, String> metadata(MessageEnvelope envelope, EmailDirection direction) {
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put("mail-from", encode(envelope.getMail() == null ? "" : envelope.getMail()));
        List<String> recipients = envelope.getRcpts() == null ? List.of() : envelope.getRcpts();
        StringBuilder list = new StringBuilder();
        int listed = 0;
        for (String recipient : recipients) {
            String encoded = encode(recipient);
            if (list.length() + encoded.length() + 1 > MAX_RECIPIENTS_LENGTH) {
                break;
            }
            list.append(list.isEmpty() ? "" : ",").append(encoded);
            listed++;
        }
        metadata.put("rcpt-to", list.toString());
        metadata.put("rcpt-count", String.valueOf(recipients.size()));
        if (listed < recipients.size()) {
            metadata.put("rcpt-listed", String.valueOf(listed));
        }
        if (direction != null) {
            metadata.put("direction", direction.name().toLowerCase());
        }
        metadata.values().removeIf(String::isEmpty);
        return metadata;
    }

    /**
     * Percent-encodes what a header value cannot carry as it is: spaces, commas, percent signs and anything
     * outside printable ASCII.
     */
    static String encode(String value) {
        StringBuilder encoded = new StringBuilder(value.length());
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xFF;
            if (c > 0x20 && c < 0x7F && c != '%' && c != ',') {
                encoded.append((char) c);
            } else {
                encoded.append('%').append(String.format("%02X", c));
            }
        }
        return encoded.toString();
    }
}
