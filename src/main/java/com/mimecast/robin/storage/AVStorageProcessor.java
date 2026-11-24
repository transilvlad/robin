package com.mimecast.robin.storage;

import com.mimecast.robin.config.BasicConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.mime.EmailParser;
import com.mimecast.robin.mime.parts.FileMimePart;
import com.mimecast.robin.mime.parts.MimePart;
import com.mimecast.robin.scanners.ClamAVClient;
import com.mimecast.robin.smtp.SmtpResponses;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.metrics.SmtpMetrics;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Storage processor for antivirus scanning using ClamAV.
 */
public class AVStorageProcessor extends AbstractStorageProcessor {
    private static final Logger log = LogManager.getLogger(AVStorageProcessor.class);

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
            ClamAVClient clamAVClient = new ClamAVClient(
                    clamAVConfig.getStringProperty("host", "localhost"),
                    Math.toIntExact(clamAVConfig.getLongProperty("port", 3310L)),
                    Math.toIntExact(clamAVConfig.getLongProperty("timeout", 30L))
            );

            var envelope = connection.getSession().getEnvelopes().getLast();
            try {
                // Scan the entire email with ClamAV, streaming to avoid buffering it in memory.
                try (InputStream messageStream = envelope.openMessageStream()) {
                    if (messageStream == null) {
                        throw new IOException("No message source available for antivirus scanning");
                    }
                    if (!isClean(clamAVClient, messageStream, "RAW", clamAVConfig, connection)) {
                        return false;
                    }
                }
                if (envelope.isBlackholed()) {
                    return true;
                }

                // Scan each non-text part with ClamAV for improved results if enabled.
                // Unframed parts (preamble/epilogue content) are scanned too: RFC 2046 readers ignore
                // them, but a lenient mail client may still render an attachment smuggled there.
                if (clamAVConfig.getBooleanProperty("scanAttachments")) {
                    List<MimePart> scanned = new ArrayList<>(emailParser.getParts());
                    scanned.addAll(emailParser.getUnframedParts());
                    for (MimePart part : scanned) {
                        if (part instanceof FileMimePart) {
                            String partInfo = part.getHeader("content-type") != null ?
                                    part.getHeader("content-type").getValue().replaceAll("\\s+", " ") :
                                    "unknown attachment";
                            if (emailParser.getUnframedParts().contains(part)) {
                                partInfo = "unframed " + partInfo;
                            }

                            if (!isClean(clamAVClient, ((FileMimePart) part).getFile(), partInfo, clamAVConfig, connection)) {
                                return false;
                            }
                            if (envelope.isBlackholed()) {
                                return true;
                            }
                        }
                    }
                }
            } catch (UncheckedIOException failure) {
                return ScannerFailurePolicy.apply(connection, envelope, "clamav",
                        onFailure, failure);
            }
        }

        return true;
    }

    /**
     * Checks if the given file is clean of viruses using ClamAV.
     *
     * @param clamAVClient The ClamAV client.
     * @param file         The file to check.
     * @param partInfo     The partInfo of the email being checked.
     * @param clamAVConfig The ClamAV configuration.
     * @param connection   The SMTP connection.
     * @return True if the file is clean, false otherwise.
     * @throws IOException If an error occurs while checking for viruses.
     */
    private boolean isClean(ClamAVClient clamAVClient, File file, String partInfo, BasicConfig clamAVConfig, Connection connection) throws IOException {
        if (clamAVClient.isInfected(file)) {
            log.warn("Virus found in {}: {}", partInfo, clamAVClient.getViruses());
            
            // Save virus detection to scan results
            Map<String, Collection<String>> viruses = clamAVClient.getViruses();
            if (viruses != null && !viruses.isEmpty()) {
                Map<String, Object> clamavResult = new HashMap<>();
                clamavResult.put("scanner", "clamav");
                clamavResult.put("infected", true);
                clamavResult.put("viruses", viruses);
                clamavResult.put("part", partInfo);
                var envelopes = connection.getSession().getEnvelopes();
                if (!envelopes.isEmpty()) {
                    envelopes.getLast().addScanResult(clamavResult);
                }
            }
            
            String onVirus = clamAVConfig.getStringProperty("onVirus", "reject");
            SmtpMetrics.incrementEmailVirusRejection();

            if ("reject".equalsIgnoreCase(onVirus)) {
                connection.write(String.format(SmtpResponses.VIRUS_FOUND_550, connection.getSession().getUID()));
                connection.markSmtpResponseSent();
                return false;
            } else if ("discard".equalsIgnoreCase(onVirus)) {
                log.warn("Virus found, discarding.");
                connection.getSession().getEnvelopes().getLast().setBlackholed(true);
                return true;
            } else {
                throw new IOException("Unsupported ClamAV onVirus action: " + onVirus);
            }

        } else {
            log.info("AV scan clean for {}", partInfo);
            
            // Save clean scan result to scan results
            Map<String, Object> clamavResult = new HashMap<>();
            clamavResult.put("scanner", "clamav");
            clamavResult.put("infected", false);
            clamavResult.put("part", partInfo);
            var envelopes = connection.getSession().getEnvelopes();
            if (!envelopes.isEmpty()) {
                envelopes.getLast().addScanResult(clamavResult);
            }
        }

        return true;
    }

    /**
     * Checks if the given input stream is clean of viruses using ClamAV.
     *
     * @param clamAVClient The ClamAV client.
     * @param inputStream  The content stream to check.
     * @param partInfo     The partInfo of the email being checked.
     * @param clamAVConfig The ClamAV configuration.
     * @param connection   The SMTP connection.
     * @return True if the content is clean, false otherwise.
     * @throws IOException If an error occurs while checking for viruses.
     */
    private boolean isClean(ClamAVClient clamAVClient, InputStream inputStream, String partInfo, BasicConfig clamAVConfig, Connection connection) throws IOException {
        if (clamAVClient.isInfected(inputStream)) {
            log.warn("Virus found in {}: {}", partInfo, clamAVClient.getViruses());

            Map<String, Collection<String>> viruses = clamAVClient.getViruses();
            if (viruses != null && !viruses.isEmpty()) {
                Map<String, Object> clamavResult = new HashMap<>();
                clamavResult.put("scanner", "clamav");
                clamavResult.put("infected", true);
                clamavResult.put("viruses", viruses);
                clamavResult.put("part", partInfo);
                var envelopes = connection.getSession().getEnvelopes();
                if (!envelopes.isEmpty()) {
                    envelopes.getLast().addScanResult(clamavResult);
                }
            }

            String onVirus = clamAVConfig.getStringProperty("onVirus", "reject");
            SmtpMetrics.incrementEmailVirusRejection();

            if ("reject".equalsIgnoreCase(onVirus)) {
                connection.write(String.format(SmtpResponses.VIRUS_FOUND_550, connection.getSession().getUID()));
                connection.markSmtpResponseSent();
                return false;
            } else if ("discard".equalsIgnoreCase(onVirus)) {
                log.warn("Virus found, discarding.");
                connection.getSession().getEnvelopes().getLast().setBlackholed(true);
                return true;
            } else {
                throw new IOException("Unsupported ClamAV onVirus action: " + onVirus);
            }
        } else {
            log.info("AV scan clean for {}", partInfo);

            Map<String, Object> clamavResult = new HashMap<>();
            clamavResult.put("scanner", "clamav");
            clamavResult.put("infected", false);
            clamavResult.put("part", partInfo);
            var envelopes = connection.getSession().getEnvelopes();
            if (!envelopes.isEmpty()) {
                envelopes.getLast().addScanResult(clamavResult);
            }
        }

        return true;
    }
}
