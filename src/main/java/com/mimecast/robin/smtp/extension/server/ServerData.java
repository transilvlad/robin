package com.mimecast.robin.smtp.extension.server;

import com.mimecast.robin.config.server.ListenerConfig;
import com.mimecast.robin.config.server.ScenarioConfig;
import com.mimecast.robin.config.server.WebhookConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Factories;
import com.mimecast.robin.mime.HeaderFraming;
import com.mimecast.robin.mime.headers.ReceivedHeader;
import com.mimecast.robin.queue.QueueDiskSpaceGuard;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.ProxyEmailDelivery;
import com.mimecast.robin.smtp.RefCountedFileMessageSource;
import com.mimecast.robin.smtp.SmtpResponses;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.connection.SmtpProtocolException;
import com.mimecast.robin.smtp.metrics.SmtpMetrics;
import com.mimecast.robin.smtp.security.SlowTransferOutputStream;
import com.mimecast.robin.smtp.security.SubmissionLimits;
import com.mimecast.robin.smtp.verb.BdatVerb;
import com.mimecast.robin.smtp.verb.Verb;
import com.mimecast.robin.smtp.webhook.WebhookResponse;
import com.mimecast.robin.storage.StorageClient;
import org.apache.commons.io.output.CountingOutputStream;

import javax.naming.LimitExceededException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * DATA extension processor.
 */
public class ServerData extends ServerProcessor {

    private static final DateTimeFormatter RECEIPT_DATE_FORMAT =
            DateTimeFormatter.ofPattern("EEE, d MMM yyyy HH:mm:ss Z", Locale.ENGLISH);

    /**
     * Number of MIME bytes received.
     */
    protected long bytesReceived = 0L;

    /**
     * Envelope limit.
     */
    private int emailSizeLimit = 10242400; // 10 MB.

    /**
     * Listener configuration for DoS protections.
     */
    private ListenerConfig listenerConfig;

    /**
     * Gets the ListenerConfig if connection was created with one.
     *
     * @return ListenerConfig or null.
     */
    private ListenerConfig getListenerConfig() {
        return listenerConfig;
    }

    /**
     * Sets listener configuration.
     *
     * @param listenerConfig Listener configuration.
     */
    public void setListenerConfig(ListenerConfig listenerConfig) {
        this.listenerConfig = listenerConfig;
    }


    /**
     * CHUNKING advert.
     *
     * @return Advert string.
     */
    @Override
    public String getAdvert() {
        return Config.getServer().isStartTls() ? "CHUNKING" : "";
    }

    /**
     * DATA processor.
     *
     * @param connection Connection instance.
     * @param verb       Verb instance.
     * @return Boolean.
     * @throws IOException Unable to communicate.
     */
    @Override
    public boolean process(Connection connection, Verb verb) throws IOException {
        super.process(connection, verb);

        long startedAt = System.nanoTime();
        boolean processed = false;
        boolean proxying = getActiveProxyConnection() != null;
        MessageEnvelope envelope = connection.getSession().getEnvelopes().isEmpty()
                ? null
                : connection.getSession().getEnvelopes().getLast();
        boolean blackholed = envelope != null && envelope.isBlackholed();
        boolean terminalMessage = verb.getKey().equals("data")
                || (verb.getKey().equals("bdat") && new BdatVerb(verb).isLast());
        if (terminalMessage) {
            connection.startMessage(verb.getKey().toLowerCase(java.util.Locale.ROOT));
        }

        try {
            if (verb.getKey().equals("bdat")) {
                processed = binary();
                log.debug("Received: {} bytes", bytesReceived);
            } else if (verb.getKey().equals("data")) {
                processed = ascii();
            }

            if (!processed) {
                return false;
            }

            // Track successful email receipt.
            SmtpMetrics.incrementEmailReceiptSuccess();
            return true;
        } catch (HeaderFraming.InvalidHeaderException e) {
            log.warn("Message refused: {}", e.getMessage());
            connection.refuseAndClose(SmtpResponses.INVALID_HEADER_FRAMING_554);
            return false;
        } catch (SmtpProtocolException e) {
            log.warn("Message refused: {}", e.getMessage());
            connection.refuseAndClose(e.getResponse());
            return false;
        } catch (SubmissionLimits.QuotaException e) {
            log.warn("Authenticated upload refused: {}", e.getMessage());
            // Unread DATA/BDAT bytes must not become SMTP commands.
            connection.refuseAndClose("451 4.7.0 Submission byte limit exceeded or unavailable");
            return false;
        } catch (IOException e) {
            // The receipt writes the reply once this is out, which is after the outcome is recorded.
            if (connection.isReadTimeout(e) && connection.getSmtpAuditContext() != null) {
                connection.getSmtpAuditContext().recordResponse(SmtpResponses.TIMEOUT_421.getBytes(StandardCharsets.US_ASCII));
            }
            throw e;
        } finally {
            if (terminalMessage) {
                String successfulOutcome = envelope != null && envelope.isBlackholed()
                        ? "blackholed" : proxying ? "proxied" : "accepted";
                long durationMillis = (System.nanoTime() - startedAt) / 1_000_000;
                connection.recordMessageOutcome(
                        envelope,
                        verb.getKey().toLowerCase(),
                        successfulOutcome,
                        processed,
                        bytesReceived,
                        durationMillis);
            }
        }
    }

    /**
     * ASCII receipt with extended timeout.
     *
     * @return Boolean.
     * @throws IOException Unable to communicate.
     */
    private boolean ascii() throws IOException {
        // Check if this envelope should be proxied.
        ProxyEmailDelivery proxyDelivery = getActiveProxyConnection();
        if (proxyDelivery != null) {
            // Proxy mode - stream email to proxy server.
            return handleProxyData(proxyDelivery);
        }

        // Check if envelope is blackholed.
        if (!connection.getSession().getEnvelopes().isEmpty() && connection.getSession().getEnvelopes().getLast().isBlackholed()) {
            // Blackholed email - read data but don't store or call webhooks.
            try {
                if (!asciiReadBlackhole("eml")) {
                    return false;
                }
            } catch (LimitExceededException e) {
                connection.write(String.format(SmtpResponses.MESSAGE_SIZE_LIMIT_EXCEEDED_552, connection.getSession().getUID()));
                return false;
            }
        } else {
            if (connection.getSession().getEnvelopes().isEmpty() || connection.getSession().getEnvelopes().getLast().getRcpts().isEmpty()) {
                connection.write(String.format(SmtpResponses.NO_VALID_RECIPIENTS_554, connection.getSession().getUID()));
                return false;
            }

            // Read email lines and store to disk.
            try {
                if (!asciiRead("eml")) {
                    return false;
                }
            } catch (LimitExceededException e) {
                connection.write(String.format(SmtpResponses.MESSAGE_SIZE_LIMIT_EXCEEDED_552, connection.getSession().getUID()));
                return false;
            }

            // Call RAW webhook after successful storage.
            if (!callRawWebhook()) {
                return false;
            }
        }

        // Send scenario response or accept message.
        Optional<ScenarioConfig> opt = connection.getScenario();
        if (opt.isPresent() && opt.get().getData() != null) {
            connection.write(opt.get().getData() + " [" + connection.getSession().getUID() + "]");
        } else {
            connection.write(String.format(SmtpResponses.RECEIVED_OK_250, connection.getSession().getUID()));
        }

        releaseCompletedEnvelopeSource();
        return true;
    }

    /**
     * Releases the just-completed message's reference-counted spool source.
     * <p>By this point the message is stored, run through the synchronous storage
     * processors, dispatched to async bots (which hold their own references via
     * {@code Session.clone()}), the RAW webhook has run and the 250 has been sent.
     * The envelope stays in the session for transaction logging, but keeping its
     * {@link RefCountedFileMessageSource} until {@code Session.close()} (connection
     * end) would accumulate spool files across every message on a long-lived
     * connection and orphan them on restart. Release it now; the file survives for
     * any async consumer and is deleted once the last reference is released. The
     * source and file refs are cleared so {@code Session.close()} neither
     * double-releases nor deletes the file via its fallback.
     */
    void releaseCompletedEnvelopeSource() {
        var envelopes = connection.getSession().getEnvelopes();
        if (envelopes.isEmpty()) {
            return;
        }
        MessageEnvelope done = envelopes.getLast();
        if (done.getMessageSource() instanceof RefCountedFileMessageSource refCounted) {
            refCounted.release();
            done.setFile(null);
        }
    }

    /**
     * Gets the active proxy connection for the current envelope.
     * <p>A connection kept open for reuse after an earlier envelope is not one for this envelope.
     *
     * @return ProxyEmailDelivery instance or null if none active.
     */
    private ProxyEmailDelivery getActiveProxyConnection() {
        if (connection.getSession().getEnvelopes().isEmpty()) {
            return null;
        }
        MessageEnvelope envelope = connection.getSession().getEnvelopes().getLast();
        for (ProxyEmailDelivery delivery : connection.getSession().getProxyConnections().values()) {
            if (delivery.isConnected() && delivery.isForCurrentEnvelope(envelope)) {
                return delivery;
            }
        }
        return null;
    }

    /**
     * Handles proxying email data to another SMTP server.
     * <p>Streams the received email to the proxy connection after storage processors accept it.
     * <p>Connection remains open for reuse with subsequent envelopes.
     *
     * @param proxyDelivery Proxy connection of the current envelope.
     * @return Boolean indicating success.
     * @throws IOException Unable to communicate.
     */
    private boolean handleProxyData(ProxyEmailDelivery proxyDelivery) throws IOException {
        // Read and temporarily store the email for proxy transmission.
        try {
            if (!asciiRead("eml")) {
                return false;
            }
        } catch (LimitExceededException e) {
            connection.write(String.format(SmtpResponses.MESSAGE_SIZE_LIMIT_EXCEEDED_552, connection.getSession().getUID()));
            return false;
        }

        // Call RAW webhook after successful storage.
        if (!callRawWebhook()) {
            // Don't close - connection may be reused for next envelope.
            return false;
        }

        if (connection.getSession().getEnvelopes().getLast().isBlackholed()) {
            connection.write(String.format(SmtpResponses.RECEIVED_OK_250, connection.getSession().getUID()));
            return true;
        }
        return proxyData(proxyDelivery);
    }

    /**
     * Streams the stored email to its proxy server via DATA command and answers the client with the outcome.
     *
     * @param proxyDelivery Proxy connection of the current envelope.
     * @return Boolean indicating success.
     * @throws IOException Unable to communicate.
     */
    private boolean proxyData(ProxyEmailDelivery proxyDelivery) throws IOException {
        try {
            boolean proxySuccess = proxyDelivery.sendData();

            // DO NOT close the connection - it will be reused for subsequent envelopes.
            // Connection is closed only when session ends (in EmailReceipt finally block).

            if (proxySuccess) {
                // Return success to the original client.
                connection.write(String.format(SmtpResponses.RECEIVED_OK_250, connection.getSession().getUID()));
                log.info("Email successfully proxied to remote server (connection remains open for reuse)");
                return true;
            } else {
                // Proxy failed, return error to client.
                connection.write(String.format(SmtpResponses.INTERNAL_ERROR_451, connection.getSession().getUID()));
                log.error("Proxy server rejected email");
                return false;
            }
        } catch (IOException e) {
            log.error("Failed to proxy email data: {}", e.getMessage());
            // Don't close - let session cleanup handle it.
            connection.write(String.format(SmtpResponses.INTERNAL_ERROR_451, connection.getSession().getUID()));
            return false;
        }
    }

    /**
     * Logs a message that was not received, telling a client that left from a storage failure.
     *
     * @param command Command the message came with.
     * @param e       Failure.
     */
    private void logReceiptFailure(String command, IOException e) {
        if (connection.isPeerLost()) {
            log.info("Client left before the end of SMTP {}: {}", command, e.getMessage());
        } else {
            log.error("Failed receiving SMTP {} into durable storage: {}", command, e.getMessage());
        }
    }

    /**
     * ASCII read.
     *
     * @param extension File extension.
     * @return Boolean.
     * @throws IOException            Unable to communicate.
     * @throws LimitExceededException Limit exceeded.
     */
    protected boolean asciiRead(String extension) throws IOException, LimitExceededException {
        if (!ensureDurableStorageAvailable()) {
            return false;
        }
        StorageClient storageClient = Factories.getStorageClient(connection, extension);
        SlowTransferOutputStream dosStream = null;

        // Storage is opened before 354, so a failure is refused before the client sends the message.
        OutputStream receipt;
        try {
            receipt = openReceiptStream(storageClient);
        } catch (IOException e) {
            abortReceipt(storageClient, e);
            log.error("Failed opening durable storage for SMTP DATA: {}", e.getMessage());
            connection.write(String.format(SmtpResponses.INTERNAL_ERROR_451, connection.getSession().getUID()));
            return false;
        }

        try (CountingOutputStream cos = new CountingOutputStream(receipt)) {
            connection.write(SmtpResponses.READY_WILLING_354);
            connection.resetSmtpResponseSent();
            startDataTimeouts();

            // Apply DoS protections if enabled.
            dosStream = slowTransferStream(cos);
            connection.readMultiline(dosStream != null ? dosStream : cos, emailSizeLimit, headerFraming());
            bytesReceived = cos.getByteCount();
        } catch (LimitExceededException e) {
            abortReceipt(storageClient, e);
            throw e;
        } catch (IOException e) {
            abortReceipt(storageClient, e);
            if (e instanceof HeaderFraming.InvalidHeaderException) {
                throw e;
            }
            if (e instanceof SubmissionLimits.QuotaException) throw e;
            if (e instanceof SmtpProtocolException) throw e;
            if (connection.isReadTimeout(e)) throw e;
            if (dosStream != null && dosStream.isSlowTransferDetected()) throw slowTransfer();

            // The message was read to its end, or the connection is lost, so the session may go on.
            logReceiptFailure("DATA", e);
            connection.write(String.format(SmtpResponses.INTERNAL_ERROR_451, connection.getSession().getUID()));
            return false;
        } finally {
            connection.setTimeout(connection.getSession().getTimeout());
        }

        if (!storageClient.save()) {
            // A storage processor may have already written a specific rejection
            // response (e.g. SpamStorageProcessor's 541, AVStorageProcessor's
            // 550). Only emit the fallback 451 when no processor did — otherwise
            // the client sees two consecutive replies for the same command.
            if (!connection.isSmtpResponseSent()) {
                connection.write(String.format(SmtpResponses.INTERNAL_ERROR_451, connection.getSession().getUID()));
            }
            return false;
        }

        return true;
    }

    private OutputStream openReceiptStream(StorageClient storageClient) throws IOException {
        OutputStream stream = storageClient.getStream();
        ReceivedHeader header = new ReceivedHeader(connection)
                .setByHostname(Config.getServer().getHostname())
                .setDate(ZonedDateTime.now().format(RECEIPT_DATE_FORMAT));
        var recipients = connection.getSession().getEnvelopes().getLast().getRcpts();
        if (recipients.size() == 1) {
            header.setRecipientAddress(recipients.getFirst());
        }
        try {
            // Keep locally generated bytes outside the inbound byte counter and size limit.
            stream.write(header.toString().getBytes(StandardCharsets.UTF_8));
            return receivingStream(stream);
        } catch (IOException e) {
            try {
                stream.close();
            } catch (IOException closeException) {
                e.addSuppressed(closeException);
            }
            throw e;
        }
    }

    /**
     * ASCII read for blackholed emails - reads data but doesn't save.
     *
     * @param extension File extension.
     * @return Boolean.
     * @throws IOException            Unable to communicate.
     * @throws LimitExceededException Limit exceeded.
     */
    protected boolean asciiReadBlackhole(String extension) throws IOException, LimitExceededException {
        connection.write(SmtpResponses.READY_WILLING_354);
        SlowTransferOutputStream dosStream = null;

        // Use a NullOutputStream to discard the data; it must still arrive as fast as a stored message.
        try (CountingOutputStream cos = new CountingOutputStream(
                receivingStream(java.io.OutputStream.nullOutputStream()))) {
            startDataTimeouts();
            dosStream = slowTransferStream(cos);
            connection.readMultiline(dosStream != null ? dosStream : cos, emailSizeLimit, headerFraming());
            bytesReceived = cos.getByteCount();
        } catch (IOException e) {
            if (dosStream != null && dosStream.isSlowTransferDetected()) throw slowTransfer();
            throw e;
        } finally {
            connection.setTimeout(connection.getSession().getTimeout());
        }

        log.info("Blackholed email - {} bytes received but not saved", bytesReceived);
        return true;
    }

    /**
     * Binary receipt.
     * <p>A message may arrive as several BDAT chunks. The first chunk opens one storage
     * receipt, every chunk is appended to it, the size limit applies to the running total,
     * and the message is saved and scanned once, after BDAT LAST.
     *
     * @return Boolean.
     * @throws IOException Unable to communicate.
     */
    private boolean binary() throws IOException {
        BdatVerb bdatVerb = new BdatVerb(verb);
        MessageEnvelope envelope = connection.getSession().getEnvelopes().isEmpty()
                ? null
                : connection.getSession().getEnvelopes().getLast();

        if (verb.getCount() == 1) {
            connection.write(SmtpResponses.INVALID_ARGS_501);
            return false;

        } else if (bdatVerb.getSize() > emailSizeLimit) {
            if (envelope != null) envelope.abortPendingReceipt();
            // The oversized chunk is not read; its bytes must not be parsed as commands.
            connection.refuseAndClose(String.format(SmtpResponses.MESSAGE_SIZE_LIMIT_EXCEEDED_552, connection.getSession().getUID()));
            return false;

        } else if (envelope != null && envelope.isTransactionEnded()) {
            // The last message is complete and no MAIL opened another (RFC 5321 3.3): drop the
            // chunk and refuse it, or it would become a second message on the finished envelope.
            discardChunk(bdatVerb);
            connection.write(String.format(SmtpResponses.NEED_MAIL_503, connection.getSession().getUID()));
            return false;

        } else if (envelope == null || envelope.getRcpts().isEmpty()) {
            discardChunk(bdatVerb);
            connection.write(String.format(SmtpResponses.NO_VALID_RECIPIENTS_554, connection.getSession().getUID()));
            return false;

        } else if (pendingBytes(envelope) + bdatVerb.getSize() > emailSizeLimit) {
            // Over the limit in total: read and drop this chunk, then fail the whole message.
            envelope.abortPendingReceipt();
            discardChunk(bdatVerb);
            connection.write(String.format(SmtpResponses.MESSAGE_SIZE_LIMIT_EXCEEDED_552, connection.getSession().getUID()));
            return false;

        } else {
            // Check if envelope is blackholed.
            boolean isBlackholed = envelope.isBlackholed();

            if (isBlackholed) {
                // Blackholed email - read bytes but don't store; the count keeps the size limit on the total.
                BdatReceipt receipt = envelope.getPendingReceipt() instanceof BdatReceipt pending ? pending
                        : BdatReceipt.discarding(new CountingOutputStream(receivingStream(OutputStream.nullOutputStream())));
                envelope.setPendingReceipt(receipt);
                try {
                    binaryRead(bdatVerb, receipt.stream());
                    bytesReceived = receipt.bytes();
                    if (bdatVerb.isLast()) headerFraming().finish();
                } catch (IOException e) {
                    envelope.setPendingReceipt(null);
                    receipt.abort();
                    throw e;
                }

                if (bdatVerb.isLast()) {
                    envelope.setPendingReceipt(null);
                    receipt.finish();
                    log.info("Blackholed email - {} bytes received but not saved", bytesReceived);
                }
            } else {
                // The first chunk opens the receipt; later chunks append to it.
                BdatReceipt receipt = envelope.getPendingReceipt() instanceof BdatReceipt pending ? pending : null;
                if (receipt == null) {
                    StorageClient storageClient = null;
                    try {
                        QueueDiskSpaceGuard.requireWritableStorageAndQueueSpace();
                        storageClient = Factories.getStorageClient(connection, "eml");
                        receipt = new BdatReceipt(storageClient, new CountingOutputStream(openReceiptStream(storageClient)));
                    } catch (IOException e) {
                        if (storageClient != null) abortReceipt(storageClient, e);
                        log.error("Durable storage unavailable for SMTP BDAT: {}", e.getMessage());
                        // The chunk is not read, so the connection is closed after the reply.
                        connection.refuseAndClose(String.format(SmtpResponses.INTERNAL_ERROR_451, connection.getSession().getUID()));
                        return false;
                    }
                    envelope.setPendingReceipt(receipt);
                }

                try {
                    binaryRead(bdatVerb, receipt.stream());
                    bytesReceived = receipt.bytes();
                    if (bdatVerb.isLast()) {
                        headerFraming().finish();
                        receipt.finish();
                    }
                } catch (IOException e) {
                    envelope.setPendingReceipt(null);
                    receipt.abort();
                    if (e instanceof HeaderFraming.InvalidHeaderException) throw e;
                    if (e instanceof SubmissionLimits.QuotaException) throw e;
                    if (e instanceof SmtpProtocolException) throw e;
                    if (connection.isReadTimeout(e)) throw e;
                    logReceiptFailure("BDAT", e);
                    String response = String.format(SmtpResponses.INTERNAL_ERROR_451, connection.getSession().getUID());
                    if (connection.isPeerLost()) {
                        // Nothing more arrives to be read as commands, and the client did not break the protocol.
                        connection.write(response);
                    } else {
                        // The rest of the chunk may be unread, so the connection is closed after the reply.
                        connection.refuseAndClose(response);
                    }
                    return false;
                }

                if (bdatVerb.isLast()) {
                    log.debug("Last chunk received, {} bytes in total.", bytesReceived);
                    envelope.setPendingReceipt(null);
                    connection.resetSmtpResponseSent();
                    if (!receipt.storageClient().save()) {
                        if (!connection.isSmtpResponseSent()) {
                            connection.write(String.format(SmtpResponses.INTERNAL_ERROR_451, connection.getSession().getUID()));
                        }
                        return false;
                    }

                    // A partial header block must not be passed to downstream content consumers.
                    if (!callRawWebhook()) {
                        return false;
                    }

                    // A proxied message the scanners kept is answered with its proxy server's outcome.
                    ProxyEmailDelivery proxyDelivery = getActiveProxyConnection();
                    if (proxyDelivery != null && !envelope.isBlackholed()) {
                        if (!proxyData(proxyDelivery)) {
                            return false;
                        }
                        releaseCompletedEnvelopeSource();
                        return true;
                    }
                }
            }

            // Scenario response or accept.
            scenarioResponse(connection.getSession().getUID());
        }

        releaseCompletedEnvelopeSource();
        return true;
    }

    /**
     * Message bytes already received in earlier BDAT chunks of this envelope.
     */
    private static long pendingBytes(MessageEnvelope envelope) {
        return envelope.getPendingReceipt() instanceof BdatReceipt receipt ? receipt.bytes() : 0L;
    }

    /**
     * Reads and drops a BDAT chunk that will not be stored, so its bytes are not parsed as commands.
     */
    private void discardChunk(BdatVerb bdatVerb) throws IOException {
        try (CountingOutputStream sink = new CountingOutputStream(OutputStream.nullOutputStream())) {
            binaryRead(bdatVerb, sink);
        }
    }

    /**
     * Wraps the receipt stream to detect slow transfers when DoS protection is enabled.
     *
     * @param output Receipt stream.
     * @return SlowTransferOutputStream instance, or null when DoS protection is disabled.
     */
    private SlowTransferOutputStream slowTransferStream(OutputStream output) {
        ListenerConfig config = getListenerConfig();
        if (config == null || !config.isDosProtectionEnabled()) {
            return null;
        }
        return new SlowTransferOutputStream(
                output,
                config.getMinDataRateBytesPerSecond(),
                config.getMaxDataTimeoutSeconds(),
                connection.getSession().getFriendAddr()
        );
    }

    /**
     * Refusal for a message or chunk that arrived too slowly.
     *
     * @return SmtpProtocolException instance.
     */
    private SmtpProtocolException slowTransfer() {
        SmtpMetrics.incrementDosSlowTransferRejection();
        return new SmtpProtocolException(String.format(SmtpResponses.INTERNAL_ERROR_451, connection.getSession().getUID())
                + " Slow transfer detected");
    }

    /**
     * Applies the extended socket timeout and, with DoS protection, a maxDataTimeoutSeconds read deadline.
     * <p>The deadline also bounds a client that trickles data without ever ending a line.
     *
     * @throws IOException Unable to communicate.
     */
    private void startDataTimeouts() throws IOException {
        connection.setTimeout(connection.getSession().getExtendedTimeout());
        ListenerConfig config = getListenerConfig();
        connection.setReadDeadline(config != null ? config.getReadDeadline(config.getMaxDataTimeoutSeconds()) : 0);
    }

    private HeaderFraming headerFraming() {
        return connection.getSession().getEnvelopes().getLast().getHeaderFraming();
    }

    private OutputStream receivingStream(OutputStream output) throws IOException {
        OutputStream limited = SubmissionLimits.receivingStream(connection, output);
        // DATA validates raw lines before transport EOL removal; BDAT validates exact chunks.
        return verb.getKey().equals("bdat") ? headerFraming().receivingStream(limited) : limited;
    }

    private void abortReceipt(StorageClient client, Exception failure) {
        try {
            client.abort();
        } catch (IOException cleanupFailure) {
            log.error("Unable to discard rejected receipt: {}", cleanupFailure.getMessage());
            failure.addSuppressed(cleanupFailure);
        }
    }

    private boolean ensureDurableStorageAvailable() throws IOException {
        try {
            QueueDiskSpaceGuard.requireWritableStorageAndQueueSpace();
            return true;
        } catch (IOException e) {
            log.error("Durable storage unavailable for SMTP DATA: {}", e.getMessage());
            connection.write(String.format(SmtpResponses.INTERNAL_ERROR_451, connection.getSession().getUID()));
            return false;
        }
    }

    /**
     * Binary read with extended timeout.
     * <p>With DoS protection, each chunk must arrive within the slow transfer limits.
     *
     * @param verb Verb instance.
     * @param cos  CountingOutputStream instance.
     * @throws IOException Unable to communicate.
     */
    protected void binaryRead(BdatVerb verb, CountingOutputStream cos) throws IOException {
        // Not closed: the receipt stream stays open across chunks.
        SlowTransferOutputStream dosStream = slowTransferStream(cos);
        try {
            startDataTimeouts();
            connection.readBytes(verb.getSize(), dosStream != null ? dosStream : cos);

        } catch (IOException e) {
            if (dosStream != null && dosStream.isSlowTransferDetected()) throw slowTransfer();
            throw e;
        } finally {
            connection.setTimeout(connection.getSession().getTimeout());
            log.info("<< BYTES {}", cos.getByteCount());
        }
    }

    /**
     * Sets email size limit.
     *
     * @param limit Limit value.
     * @return ServerData instance.
     */
    public ServerData setEmailSizeLimit(int limit) {
        this.emailSizeLimit = limit;
        return this;
    }

    /**
     * Scenario response.
     *
     * @param uid UID.
     * @throws IOException Unable to communicate.
     */
    private void scenarioResponse(String uid) throws IOException {
        Optional<ScenarioConfig> opt = connection.getScenario();
        if (opt.isPresent() && opt.get().getData() != null) {
            connection.write(opt.get().getData() + " [" + uid + "]");
        }

        // Accept all.
        else {
            connection.write(String.format(SmtpResponses.CHUNK_OK_250, uid));
        }
    }

    /**
     * Calls RAW webhook if configured.
     *
     * @return Boolean indicating whether to continue processing.
     * @throws IOException Unable to communicate.
     */
    private boolean callRawWebhook() throws IOException {
        if (!connection.getSession().getEnvelopes().isEmpty()
                && connection.getSession().getEnvelopes().getLast().isBlackholed()) {
            return true;
        }
        try {
            Map<String, WebhookConfig> webhooks = Config.getServer().getWebhooks();

            String filePath = connection.getSession().getEnvelopes().isEmpty() ? null :
                    connection.getSession().getEnvelopes().getLast().getFile();

            if (filePath == null || filePath.isEmpty()) {
                return true;
            }

            if (webhooks.containsKey("raw")) {
                WebhookConfig rawCfg = webhooks.get("raw");
                if (rawCfg.isEnabled()) {
                    log.debug("Calling RAW webhook");
                    WebhookResponse response = Factories.getWebhookCaller().callRaw(rawCfg, connection);
                    String smtpResponse = Factories.getWebhookCaller().extractSmtpResponse(response.getBody());
                    if (smtpResponse != null) {
                        connection.write(smtpResponse + " [" + connection.getSession().getUID() + "]");
                        return !smtpResponse.startsWith("4") && !smtpResponse.startsWith("5"); // Stop processing, webhook provided response.
                    }

                    if (!response.isSuccess()) {
                        WebhookConfig config = webhooks.get("raw");
                        if (config.isIgnoreErrors()) {
                            log.warn("RAW webhook failed but ignoring errors: {}", response.getStatusCode());
                            return true; // Continue processing despite error.
                        } else {
                            // Send 451 temporary error.
                            connection.write(String.format(SmtpResponses.INTERNAL_ERROR_451, connection.getSession().getUID()));
                            return false; // Stop processing.
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.error("Error calling RAW webhook: {}", e.getMessage());
            connection.write(String.format(SmtpResponses.INTERNAL_ERROR_451, connection.getSession().getUID()));
            return false;
        }

        return true;
    }

    /**
     * Gets bytes received.
     *
     * @return Integer.
     */
    public long getBytesReceived() {
        return bytesReceived;
    }
}
