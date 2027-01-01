package com.mimecast.robin.storage;

import com.mimecast.robin.config.server.ServerConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.mime.EmailParser;
import com.mimecast.robin.queue.QueueFiles;
import com.mimecast.robin.queue.RelaySession;
import com.mimecast.robin.scanners.ScannerDeliveryMetadata;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.SmtpResponses;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.util.PathUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Local storage processor for mailbox storage.
 * <p>Copies emails from tmp storage to recipient-specific mailbox folders.
 */
public class LocalStorageProcessor extends AbstractStorageProcessor {
    private static final Logger log = LogManager.getLogger(LocalStorageProcessor.class);

    // Longest name of a folder, in bytes, on the usual file systems.
    private static final int MAX_NAME_BYTES = 255;

    /**
     * Checks if a mailbox folder can be named after an address.
     *
     * @param recipient Recipient address.
     * @return False if the address has no domain, as a bare postmaster, or has parts that cannot name a folder.
     */
    public static boolean hasMailbox(String recipient) {
        return mailbox("", recipient) != null;
    }

    /**
     * Gets the mailbox folder of a recipient.
     *
     * @param basePath  Storage path.
     * @param recipient Recipient address.
     * @return Path of the folder, or null if none can be named after the address.
     */
    private static Path mailbox(String basePath, String recipient) {
        // A quoted local part may contain an @ of its own.
        int at = recipient.lastIndexOf('@');
        if (at < 1) {
            return null;
        }
        String domain = folder(recipient.substring(at + 1));
        String username = folder(recipient.substring(0, at));
        try {
            return domain == null || username == null ? null : Paths.get(basePath, domain, username);
        } catch (IllegalArgumentException e) {
            return null; // A character the file system does not take.
        }
    }

    private static String folder(String name) {
        try {
            String folder = PathUtils.normalize(name);
            return folder == null || folder.isEmpty()
                    || folder.getBytes(StandardCharsets.UTF_8).length > MAX_NAME_BYTES ? null : folder;
        } catch (IllegalArgumentException | NullPointerException e) {
            return null; // Not a name, such as one with a NUL or two dots.
        }
    }

    /**
     * Processes the email for local mailbox storage.
     *
     * @param connection  Connection instance.
     * @param emailParser EmailParser instance.
     * @return True if processing succeeds.
     * @throws IOException If an I/O error occurs during processing.
     */
    @Override
    protected boolean processInternal(Connection connection, EmailParser emailParser) throws IOException {
        ServerConfig config = Config.getServer();

        // Check if local mailbox storage is enabled.
        if (!config.getStorage().getBooleanProperty("localMailbox")) {
            log.debug("Local mailbox storage disabled by configuration (localMailbox=false). Skipping.");
            return true;
        }

        if (connection.getSession().getEnvelopes().isEmpty()) {
            log.warn("No envelopes present for local storage processing (session UID: {}). Skipping.", connection.getSession().getUID());
            return true;
        }

        MessageEnvelope envelope = connection.getSession().getEnvelopes().getLast();
        if (!envelope.hasMessageSource()) {
            log.error("No message source available for local storage processing");
            return false;
        }

        // Handle outbound vs inbound differently.
        if (connection.getSession().isOutbound()) {
            // For outbound, save once to sender's outbox.
            saveToOutbox(envelope, envelope.getMail());
        } else {
            // For inbound, save to each recipient's mailbox.
            if (!saveToRecipientMailboxes(connection, envelope, envelope.getRcpts())) {
                connection.write(String.format(SmtpResponses.UNKNOWN_MAILBOX_550, connection.getSession().getUID()));
                connection.markSmtpResponseSent();
                return false;
            }
        }

        log.debug("Completed local storage processing for uid={}", connection.getSession().getUID());
        return true;
    }

    /**
     * Save email to sender's outbox (for outbound emails).
     *
     * @param envelope Source message envelope.
     * @param sender   Sender email address.
     * @throws IOException If an I/O error occurs.
     */
    private void saveToOutbox(MessageEnvelope envelope, String sender) throws IOException {
        ServerConfig config = Config.getServer();
        String basePath = config.getStorage().getStringProperty("path", "/tmp/store");
        String outboundFolder = config.getStorage().getStringProperty("outboundFolder", ".Sent/new");

        // Parse sender email to get domain and username.
        String[] splits = sender.split("@");
        if (splits.length != 2) {
            log.warn("Invalid sender email format: {}", sender);
            return;
        }

        String domain = PathUtils.normalize(splits[1]);
        String username = PathUtils.normalize(splits[0]);

        // Build destination path: basePath/domain/username/outboundFolder/.
        String destPath = Paths.get(basePath, domain, username, outboundFolder).toString();

        // Create directory if needed.
        if (!PathUtils.makePath(destPath)) {
            log.error("Failed to create destination path: {}", destPath);
            throw new IOException("Failed to create destination path: " + destPath);
        }

        // Generate destination filename.
        String sourceFile = envelope.getFile();
        String fileName = new File(sourceFile).getName();
        String destFile = Paths.get(destPath, fileName).toString();

        saveEmail(envelope, destFile);

        log.info("Saved outbound email to sender outbox: {}", destFile);
    }

    /**
     * Save email to each recipient's mailbox (for inbound emails).
     * <p>If one of them cannot be written, none keeps it: the message is refused for its sender to retry, and
     * the retry stores a copy for each again.
     * <p>A recipient no mailbox can be named after was refused at RCPT. One that got here all the same, as
     * its settings changed since, does not keep the others from their copy: the sender is notified of it.
     *
     * @param connection Connection instance.
     * @param envelope   Source message envelope.
     * @param recipients List of recipient email addresses.
     * @return False if the message has no other recipient, so nothing was saved and it is to be refused.
     * @throws IOException If an I/O error occurs.
     */
    private boolean saveToRecipientMailboxes(Connection connection, MessageEnvelope envelope, List<String> recipients) throws IOException {
        ServerConfig config = Config.getServer();
        String basePath = config.getStorage().getStringProperty("path", "/tmp/store");
        String inboundFolder = config.getStorage().getStringProperty("inboundFolder", "new");

        // Each copy saved, with the earlier message of the same name it replaced, if any.
        Map<Path, Path> saved = new LinkedHashMap<>();
        List<String> refused = new ArrayList<>();
        try {
            for (String recipient : recipients) {
                // Skip bot addresses - they are handled by bot processors.
                if (envelope != null && envelope.isBotAddress(recipient)) {
                    log.debug("Skipping storage for bot address: {}", recipient);
                    continue;
                }

                Path mailbox = mailbox(basePath, recipient);
                if (mailbox == null) {
                    log.warn("No local mailbox can be named after the recipient: {}", recipient);
                    refused.add(recipient);
                    continue;
                }

                // Build destination path: basePath/domain/username/inboundFolder/.
                String destPath = mailbox.resolve(inboundFolder).toString();

                // Create directory if needed.
                if (!PathUtils.makePath(destPath)) {
                    throw new IOException("Failed to create destination path: " + destPath);
                }

                // Generate destination filename.
                String sourceFile = envelope.getFile();
                String fileName = new File(sourceFile).getName();
                String destFile = Paths.get(destPath, fileName).toString();

                Path copy = Path.of(destFile);
                if (!saved.containsKey(copy)) {
                    saved.put(copy, keepEarlier(copy));
                }
                String storedSha256 = saveEmail(envelope, destFile);
                saveScannerMetadata(envelope, mailbox, Paths.get(destFile), storedSha256,
                        recipient);

                log.info("Saved inbound email to recipient mailbox: {} for recipient: {}", destFile, recipient);
            }
            // The proxy server has the message for a proxied recipient, which only goes without its copy.
            if (!refused.isEmpty() && !isProxied(connection, envelope)) {
                if (refused.size() == recipients.size()) {
                    return false;
                }
                for (String recipient : refused) {
                    connection.getSession().getSessionTransactionList().addTransaction("LOCAL",
                            String.format(SmtpResponses.UNKNOWN_MAILBOX_550, connection.getSession().getUID()), true);
                    RelaySession bounce = MailboxStorageProcessor.createBounce(connection, recipient);
                    if (bounce != null) {
                        QueueFiles.enqueue(bounce);
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            for (Map.Entry<Path, Path> copy : saved.entrySet()) {
                try {
                    if (copy.getValue() != null) {
                        Files.move(copy.getValue(), copy.getKey(), StandardCopyOption.REPLACE_EXISTING);
                    } else {
                        Files.deleteIfExists(copy.getKey());
                    }
                } catch (IOException ex) {
                    e.addSuppressed(ex);
                }
            }
            throw e;
        }
        for (Path earlier : saved.values()) {
            if (earlier != null) {
                Files.deleteIfExists(earlier);
            }
        }
        return true;
    }

    private static boolean isProxied(Connection connection, MessageEnvelope envelope) {
        return connection.getSession().getProxyConnections().values().stream()
                .anyMatch(proxy -> proxy.isConnected() && proxy.isForCurrentEnvelope(envelope));
    }

    /**
     * Keeps the message a copy is about to replace, which has its name when a header of the message names the file.
     *
     * @param copy Path of the copy.
     * @return Path the earlier message is kept at, or null if there is none.
     * @throws IOException If it cannot be kept.
     */
    private Path keepEarlier(Path copy) throws IOException {
        if (!Files.isRegularFile(copy)) {
            return null;
        }
        Path earlier = Files.createTempFile(copy.getParent(), "." + copy.getFileName(), ".tmp");
        try {
            return Files.copy(copy, earlier, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
        } catch (IOException e) {
            Files.deleteIfExists(earlier);
            throw e;
        }
    }

    /**
     * Save the received message unchanged.
     * <p>It gets its name once it is complete, so a mailbox never shows a part of a message.
     *
     * @param envelope Source message envelope.
     * @param destFile Destination email file path.
     * @return Lowercase hexadecimal SHA-256 of the saved copy.
     * @throws IOException If an I/O error occurs.
     */
    private String saveEmail(MessageEnvelope envelope, String destFile) throws IOException {
        MessageDigest digest = ScannerDeliveryMetadata.sha256();
        Path target = Path.of(destFile);
        Path partial = target.resolveSibling("." + target.getFileName() + ".tmp");
        try {
            try (InputStream fis = envelope.openMessageStream();
                 OutputStream fos = new DigestOutputStream(new FileOutputStream(partial.toFile()), digest)) {
                fis.transferTo(fos);
            }
            Files.move(partial, target, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(partial);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    /**
     * Saves which external scans checked a recipient's copy, so a scanner can reuse their results.
     * <p>A copy is delivered without them when they cannot be saved.
     *
     * @param envelope     Source message envelope.
     * @param mailbox      Recipient's mailbox folder.
     * @param message      Saved copy.
     * @param storedSha256 Hash of the saved copy.
     * @param recipient    Recipient address.
     */
    private void saveScannerMetadata(MessageEnvelope envelope, Path mailbox, Path message, String storedSha256,
                                     String recipient) {
        try {
            ScannerDeliveryMetadata.write(mailbox, message, storedSha256, recipient, envelope.getScanResults());
        } catch (IOException e) {
            log.warn("Could not save scanner references for {} ({})", message, e.getClass().getSimpleName());
        }
    }
}
