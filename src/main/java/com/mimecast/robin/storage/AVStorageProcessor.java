package com.mimecast.robin.storage;

import com.mimecast.robin.config.BasicConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.mime.EmailParser;
import com.mimecast.robin.mime.headers.ChaosHeaders;
import com.mimecast.robin.mime.parts.FileMimePart;
import com.mimecast.robin.mime.parts.MimePart;
import com.mimecast.robin.scanners.ClamAVClient;
import com.mimecast.robin.scanners.RspamdMessageMutations;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.SmtpResponses;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.metrics.SmtpMetrics;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Storage processor for antivirus scanning using ClamAV.
 */
public class AVStorageProcessor extends AbstractStorageProcessor {
    private static final Logger log = LogManager.getLogger(AVStorageProcessor.class);

    /**
     * Header carrying the ClamAV verdict when {@code onVirus} is {@code tag}.
     */
    public static final String TAG_HEADER = "X-Scanner-ClamAV";
    private static final int MAX_TAGGED_SIGNATURES = 10;

    /**
     * Processes the email for antivirus scanning using ClamAV.
     *
     * @param connection  Connection instance.
     * @param emailParser EmailParser instance.
     * @return True if processing may continue, including when a configured failure policy bypasses ClamAV.
     * @throws IOException If an I/O error occurs during processing.
     */
    @Override
    protected boolean processInternal(Connection connection, EmailParser emailParser) throws IOException {
        BasicConfig clamAVConfig = Config.getServer().getClamAV();

        if (clamAVConfig.getBooleanProperty("enabled")) {
            String onFailure = ScannerFailurePolicy.validate(clamAVConfig.getStringProperty("onFailure", "defer"));
            String onVirus = clamAVConfig.getStringProperty("onVirus", "reject").toLowerCase(Locale.ROOT);
            ClamAVClient clamAVClient = new ClamAVClient(
                    clamAVConfig.getStringProperty("host", "localhost"),
                    Math.toIntExact(clamAVConfig.getLongProperty("port", 3310L)),
                    Math.toIntExact(clamAVConfig.getLongProperty("timeout", 30L))
            );

            var envelope = connection.getSession().getEnvelopes().getLast();
            Set<String> signatures = new LinkedHashSet<>();
            try {
                if (isChaosFailed(emailParser, ChaosHeaders.TARGET_CLAMAV_CLIENT)) {
                    throw new UncheckedIOException(new IOException("ClamAV scan failed by chaos header"));
                }

                // Scan the entire email with ClamAV, streaming to avoid buffering it in memory. The message is
                // opened again for a second scan when ClamAV drops the first, as one that is restarted does.
                boolean rawInfected = clamAVClient.isInfected(() -> {
                    InputStream messageStream = envelope.openMessageStream();
                    if (messageStream == null) {
                        throw new IOException("No message source available for antivirus scanning");
                    }
                    return messageStream;
                });
                if (!isClean(clamAVClient, rawInfected, "RAW", onVirus, connection, signatures)) {
                    return false;
                }
                if (envelope.isBlackholed()) {
                    return true;
                }

                // Scan each non-text part with ClamAV for improved results if enabled.
                // Unframed parts (preamble/epilogue content) are scanned too: RFC 2046 readers ignore
                // them, but a lenient mail client may still render an attachment smuggled there.
                // Empty parts hold nothing to scan, and all part scans share one deadline so a message
                // with many parts cannot hold the connection for one ClamAV timeout per part.
                if (clamAVConfig.getBooleanProperty("scanAttachments")) {
                    long attachmentsDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(
                            Config.getServer().getClamAVScanAttachmentsTimeout());
                    List<MimePart> scanned = new ArrayList<>(emailParser.getParts());
                    scanned.addAll(emailParser.getUnframedParts());
                    Set<MimePart> unframed = Collections.newSetFromMap(new IdentityHashMap<>());
                    unframed.addAll(emailParser.getUnframedParts());
                    for (MimePart part : scanned) {
                        if (part instanceof FileMimePart && part.getSize() > 0) {
                            if (System.nanoTime() - attachmentsDeadline >= 0) {
                                throw new UncheckedIOException(new IOException("ClamAV attachment scans exceeded "
                                        + "scanAttachmentsTimeout"));
                            }
                            String partInfo = part.getHeader("content-type") != null ?
                                    part.getHeader("content-type").getValue().replaceAll("\\s+", " ") :
                                    "unknown attachment";
                            if (unframed.contains(part)) {
                                partInfo = "unframed " + partInfo;
                            }

                            boolean infected = clamAVClient.isInfected(((FileMimePart) part).getFile());
                            if (!isClean(clamAVClient, infected, partInfo, onVirus, connection, signatures)) {
                                return false;
                            }
                            if (envelope.isBlackholed()) {
                                return true;
                            }
                        }
                    }
                }
            } catch (UncheckedIOException failure) {
                boolean proceed = ScannerFailurePolicy.apply(connection, envelope, "clamav", onFailure, failure);
                if (proceed && onVirus.equals("tag")) {
                    tag(envelope, "failed");
                }
                return proceed;
            }
            if (onVirus.equals("tag")) {
                tag(envelope, signatures.isEmpty() ? "clean" : "infected; signatures=" + signatures.stream()
                        .limit(MAX_TAGGED_SIGNATURES).collect(Collectors.joining(",")));
            }
        }

        return true;
    }

    /**
     * Records a ClamAV verdict and applies the configured virus action.
     *
     * @param clamAVClient The ClamAV client holding the detected viruses.
     * @param infected     Whether the scanned content is infected.
     * @param partInfo     The part of the email that was checked.
     * @param onVirus      Configured virus action: reject, discard or tag.
     * @param connection   The SMTP connection.
     * @param signatures   Collects detected signature names for tagging.
     * @return True if processing may continue, false if a rejection was sent.
     * @throws IOException If the rejection cannot be written.
     */
    private boolean isClean(ClamAVClient clamAVClient, boolean infected, String partInfo, String onVirus,
                            Connection connection, Set<String> signatures) throws IOException {
        var envelopes = connection.getSession().getEnvelopes();
        Map<String, Object> clamavResult = new HashMap<>();
        clamavResult.put("scanner", "clamav");
        clamavResult.put("infected", infected);
        clamavResult.put("part", partInfo);
        if (!infected) {
            log.info("AV scan clean for {}", partInfo);
            if (!envelopes.isEmpty()) {
                envelopes.getLast().addScanResult(clamavResult);
            }
            return true;
        }

        if (!Set.of("reject", "discard", "tag").contains(onVirus)) {
            throw new IOException("Unsupported ClamAV onVirus action: " + onVirus);
        }
        Map<String, Collection<String>> viruses = clamAVClient.getViruses();
        log.warn("Virus found in {}: {}", partInfo, viruses);
        if (viruses != null && !viruses.isEmpty()) {
            clamavResult.put("viruses", viruses);
            clamavResult.put("action", onVirus);
            if (!envelopes.isEmpty()) {
                envelopes.getLast().addScanResult(clamavResult);
            }
            viruses.values().forEach(names -> names.forEach(name -> signatures.add(safeSignature(name))));
        }
        signatures.remove("");

        if (onVirus.equals("tag")) {
            log.warn("Virus found, tagging and accepting.");
            if (signatures.isEmpty()) {
                signatures.add("unknown");
            }
            return true;
        }
        SmtpMetrics.incrementEmailVirusRejection();
        if (onVirus.equals("discard")) {
            log.warn("Virus found, discarding.");
            envelopes.getLast().setBlackholed(true);
            return true;
        }
        connection.write(String.format(SmtpResponses.VIRUS_FOUND_550, connection.getSession().getUID()));
        connection.markSmtpResponseSent();
        return false;
    }

    /**
     * Replaces any sender-supplied ClamAV tag with Robin's verdict.
     *
     * @param envelope Envelope whose message is tagged.
     * @param value    Header value.
     * @throws IOException If the message cannot be rewritten.
     */
    private static void tag(MessageEnvelope envelope, String value) throws IOException {
        if (!envelope.hasMessageSource()) {
            return;
        }
        RspamdMessageMutations.applyExternalHeaders(envelope, Set.of(), List.<String[]>of(new String[]{TAG_HEADER, value}));
    }

    private static String safeSignature(String name) {
        return name == null ? "" : name.replaceAll("[^A-Za-z0-9._:-]", "_");
    }
}