package com.mimecast.robin.bots;

import com.mimecast.robin.main.Config;
import com.mimecast.robin.mime.EmailBuilder;
import com.mimecast.robin.mime.EmailParser;
import com.mimecast.robin.mime.headers.MimeHeaders;
import com.mimecast.robin.mime.parts.MimePart;
import com.mimecast.robin.mx.SessionRouting;
import com.mimecast.robin.queue.QueueFiles;
import com.mimecast.robin.queue.RelaySession;
import com.mimecast.robin.queue.RetryScheduler;
import com.mimecast.robin.signing.DkimSigningHelper;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.session.EmailDirection;
import com.mimecast.robin.smtp.session.Session;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Utility class for common bot operations.
 * <p>Provides shared functionality for bot processors including address stripping,
 * email storage, and response queueing.
 */
public class BotHelper {
    private static final Logger log = LogManager.getLogger(BotHelper.class);
    private static final int FILE_BUFFER_SIZE = 8192;

    /**
     * Largest decompressed report the report bots read from one attachment.
     * <p>A small compressed attachment can expand without bound, so reading stops here.
     */
    static final int MAX_REPORT_BYTES = 32 * 1024 * 1024;

    /**
     * Most ZIP entries the report bots look through for a report.
     */
    static final int MAX_ZIP_ENTRIES = 16;

    /**
     * Reads a decompressed report, failing once it exceeds {@link #MAX_REPORT_BYTES}.
     *
     * @param input Decompressing input stream.
     * @return Report bytes.
     * @throws IOException If reading fails or the report is too large.
     */
    static byte[] readReport(InputStream input) throws IOException {
        byte[] content = input.readNBytes(MAX_REPORT_BYTES + 1);
        if (content.length > MAX_REPORT_BYTES) {
            throw new IOException("Decompressed report exceeds " + MAX_REPORT_BYTES + " bytes");
        }
        return content;
    }

    /**
     * Strips token and reply address from bot address.
     * <p>Converts robotSession+token+reply+user@domain.com@example.com to robotSession@example.com
     *
     * @param botAddress Bot address to strip.
     * @return Stripped bot address.
     */
    public static String stripBotAddress(String botAddress) {
        if (botAddress == null || !botAddress.contains("+")) {
            return botAddress;
        }

        // Extract base address and domain.
        int firstPlusIndex = botAddress.indexOf('+');
        int atIndex = botAddress.lastIndexOf('@');

        if (firstPlusIndex != -1 && atIndex != -1 && firstPlusIndex < atIndex) {
            String prefix = botAddress.substring(0, firstPlusIndex);
            String domain = botAddress.substring(atIndex);
            return prefix + domain;
        }

        return botAddress;
    }

    /**
     * Precedence values marking bulk or mailing list mail, which gets no automatic reply.
     */
    private static final Set<String> NO_REPLY_PRECEDENCE = Set.of("bulk", "list", "junk");

    /**
     * Checks whether a bot may reply to a message, following RFC 3834 section 2.
     * <p>No reply is sent for a null reverse path, nor for a message that is automatically
     * submitted. This keeps bots from looping with other automatic responders.
     * Unless the bot replies to bulk mail, no reply is sent for a message that is bulk, junk
     * or from a mailing list either.
     *
     * @param connection  Connection that received the message.
     * @param emailParser Parsed message, may be null.
     * @param replyToBulk Whether Precedence bulk, list or junk and List-Id do not stop the reply.
     * @return True if a reply may be sent.
     */
    public static boolean isReplyAllowed(Connection connection, EmailParser emailParser, boolean replyToBulk) {
        var envelopes = connection.getSession().getEnvelopes();
        String mail = envelopes.isEmpty() ? null : envelopes.getLast().getMail();
        if (mail == null || mail.isBlank()) {
            log.info("Bot reply skipped: message has a null reverse path");
            return false;
        }
        if (emailParser == null) {
            return true;
        }
        MimeHeaders headers = emailParser.getHeaders();
        String autoSubmitted = headers.get("Auto-Submitted")
                .map(header -> header.getCleanValue().toLowerCase(Locale.ROOT)).orElse("no");
        if (!autoSubmitted.equals("no")) {
            log.info("Bot reply skipped: message is Auto-Submitted: {}", autoSubmitted);
            return false;
        }
        if (replyToBulk) {
            return true;
        }
        String precedence = headers.get("Precedence")
                .map(header -> header.getCleanValue().toLowerCase(Locale.ROOT)).orElse("");
        if (NO_REPLY_PRECEDENCE.contains(precedence)) {
            log.info("Bot reply skipped: message has Precedence: {}", precedence);
            return false;
        }
        if (headers.get("List-Id").isPresent()) {
            log.info("Bot reply skipped: message is from a mailing list");
            return false;
        }
        return true;
    }

    /**
     * Writes the email to an .eml file in the store folder.
     *
     * @param emailStream The email content stream.
     * @param sessionUid  The session UID for filename.
     * @return The absolute path to the written .eml file.
     * @throws IOException If an I/O error occurs.
     */
    public static String writeEmailToStore(ByteArrayOutputStream emailStream, String sessionUid) throws IOException {
        String basePath = Config.getServer().getStorage().getStringProperty("path", "/tmp/store");
        Path storePath = Paths.get(basePath);
        Files.createDirectories(storePath);

        // Create unique filename using thread-safe DateTimeFormatter.
        String filename = String.format("%s-%s.eml",
                LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")),
                sessionUid);
        Path emailFile = storePath.resolve(filename);

        // Write email to disk.
        try (BufferedOutputStream fos = new BufferedOutputStream(new FileOutputStream(emailFile.toFile()), FILE_BUFFER_SIZE)) {
            emailStream.writeTo(fos);
            log.debug("Wrote bot response email to store: {}", emailFile);
        }

        return emailFile.toString();
    }

    /**
     * Queues a bot response email for delivery.
     * <p>This method handles the common logic for creating and queueing bot response emails:
     * <ul>
     *   <li>Creates message envelope</li>
     *   <li>Creates outbound session</li>
     *   <li>Resolves MX records via SessionRouting</li>
     *   <li>Builds MIME email with provided parts, marked {@code Auto-Submitted: auto-replied}</li>
     *   <li>Writes email to store</li>
     *   <li>Signs it, then queues it for delivery with a null reverse path so that it cannot cause a bounce loop, see {@link #signAndQueue(RelaySession, int)}</li>
     * </ul>
     *
     * @param originalSession Original SMTP session.
     * @param botAddress      Bot address that received the request.
     * @param replyTo         Recipient address.
     * @param subject         Email subject line.
     * @param mimeParts       List of MIME parts to include in the email.
     * @throws IOException If an I/O error occurs during email creation or storage.
     */
    public static void queueBotResponse(Session originalSession, String botAddress, String replyTo,
                                        String subject, List<MimePart> mimeParts) throws IOException {
        // Create envelope for response.
        MessageEnvelope envelope = new MessageEnvelope();
        envelope.setMail(stripBotAddress(botAddress));
        envelope.setRcpt(replyTo);
        envelope.setSubject(subject);

        // Create outbound session for delivery.
        Session outboundSession = new Session();
        outboundSession.setDirection(EmailDirection.OUTBOUND);
        outboundSession.setEhlo(Config.getServer().getHostname());
        outboundSession.getEnvelopes().add(envelope);

        // Use SessionRouting to resolve MX records for the recipient domain.
        SessionRouting routing = new SessionRouting(outboundSession);
        var routedSessions = routing.getSessions();

        if (routedSessions.isEmpty()) {
            log.error("Dropping response, no MX routes found for recipient: {}", replyTo);
            return;
        }

        // Use the first routed session (primary MX).
        Session routedSession = routedSessions.getFirst();
        if (routedSession.getMx() == null || routedSession.getMx().isEmpty()) {
            log.error("Dropping response, no MX records found for recipient: {}", replyTo);
            return;
        }

        // Get the envelope from the routed session sinc it was cloned.
        envelope = routedSession.getEnvelopes().getFirst();

        // Build MIME email with EmailBuilder.
        ByteArrayOutputStream emailStream = new ByteArrayOutputStream();
        EmailBuilder builder = new EmailBuilder(routedSession, envelope)
                .addHeader("Subject", envelope.getSubject())
                .addHeader("To", replyTo)
                .addHeader("From", envelope.getMail())
                .addHeader("Auto-Submitted", "auto-replied");

        // Add all provided MIME parts.
        for (MimePart part : mimeParts) {
            builder.addPart(part);
        }

        builder.writeTo(emailStream);

        // Write email to .eml file in store folder.
        String emlFilePath = writeEmailToStore(emailStream, routedSession.getUID());

        // Set the file path on the envelope (not the stream).
        envelope.setFile(emlFilePath);

        // Create relay session and queue.
        RelaySession relaySession = new RelaySession(routedSession);
        relaySession.setProtocol("ESMTP");

        signAndQueue(relaySession, 1);
    }

    /**
     * Signs a bot response and queues it for delivery.
     * <p>Bot responses are built in-process rather than accepted over SMTP, so they never hit the
     * signing hook in {@code RelayMessage.deliver()}, and have no sender to retry them when signing
     * fails. A response is therefore signed in the store folder, before it enters the queue folder.
     * While the signing lookup or the signer fails it stays in the store folder and is tried again on the relay
     * queue's retry schedule, as undeliverable outbound mail is, rather than sent unsigned. It is deleted once
     * that schedule runs out. A response waiting to be signed is held in memory, so a restart drops it.
     * A key that is missing, unreadable or invalid is not waited for, as retrying cannot fix it: the
     * response is queued without that signature, as other outbound mail is.
     *
     * @param relaySession Relay session of the response, its envelope file in the store folder.
     * @param attempt      Signing attempt, from 1.
     * @return True if queued, false if deferred or dropped.
     * @throws IOException If the signed response cannot be queued.
     */
    static boolean signAndQueue(RelaySession relaySession, int attempt) throws IOException {
        try {
            DkimSigningHelper.applyDkimSignaturesIfEnabled(relaySession);
        } catch (IOException e) {
            deferSigning(relaySession, attempt, e.getMessage());
            return false;
        }

        // Send with a null reverse path (RFC 3834 section 3.3), once signing has used the bot domain.
        MessageEnvelope envelope = relaySession.getSession().getEnvelopes().getFirst();
        envelope.setMail("");

        // Persist envelope files to queue folder and enqueue, then delete original.
        Path originalFile = Path.of(envelope.getFile());
        try {
            QueueFiles.enqueue(relaySession);
        } finally {
            Files.deleteIfExists(originalFile);
        }

        log.info("Queued bot response for delivery to: {}", recipient(relaySession));
        return true;
    }

    /**
     * Schedules the next signing attempt of a bot response, or deletes it once the retry schedule runs out.
     *
     * @param relaySession Relay session of the response.
     * @param attempt      Signing attempt that failed.
     * @param error        Signing failure.
     */
    private static void deferSigning(RelaySession relaySession, int attempt, String error) {
        int delay = RetryScheduler.getNextRetry(attempt);
        if (delay < 0) {
            log.error("Dropping bot response to {}, unable to sign it after {} attempts: {}",
                    recipient(relaySession), attempt, error);
            try {
                Files.deleteIfExists(Path.of(relaySession.getSession().getEnvelopes().getFirst().getFile()));
            } catch (IOException e) {
                log.error("Unable to delete dropped bot response: {}", e.getMessage());
            }
            return;
        }

        log.warn("Deferring bot response to {} for {}s, unable to sign it: {}", recipient(relaySession), delay, error);
        signingRetry.schedule(() -> {
            try {
                signAndQueue(relaySession, attempt + 1);
            } catch (IOException | RuntimeException e) {
                log.error("Failed to queue bot response to {}: {}", recipient(relaySession), e.getMessage(), e);
            }
        }, delay);
    }

    private static String recipient(RelaySession relaySession) {
        return String.join(", ", relaySession.getSession().getEnvelopes().getFirst().getRcpts());
    }

    /**
     * Schedules a task after a delay in seconds.
     */
    @FunctionalInterface
    interface Scheduler {
        void schedule(Runnable task, long delaySeconds);
    }

    /**
     * Runs the signing retries of bot responses. Replaced in tests.
     */
    static volatile Scheduler signingRetry = new Scheduler() {
        private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "bot-response-signing");
            thread.setDaemon(true);
            return thread;
        });

        @Override
        public void schedule(Runnable task, long delaySeconds) {
            executor.schedule(task, delaySeconds, TimeUnit.SECONDS);
        }
    };
}
