package com.mimecast.robin.signing;

import com.mimecast.robin.config.server.RspamdConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Factories;
import com.mimecast.robin.mime.headers.ChaosHeaders;
import com.mimecast.robin.mime.headers.MimeHeader;
import com.mimecast.robin.queue.RelaySession;
import com.mimecast.robin.config.server.RspamdConfig.DkimSigningConfig;
import com.mimecast.robin.signing.DkimKeySource.SigningKey;
import com.mimecast.robin.signing.DkimSigningMetrics.Reason;
import com.mimecast.robin.smtp.MessageEnvelope;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Applies DKIM signatures to outbound {@link RelaySession} envelope files.
 * <p>
 * Every code path that enqueues an outbound message to the persistent relay queue must
 * invoke {@link #applyDkimSignaturesIfEnabled(RelaySession)} before enqueueing, so that
 * the signature is baked into the file that the queue processor later delivers. Retries
 * of a queued file therefore transmit the already-signed bytes unchanged.
 * <p>
 * There are two such call sites today:
 * <ul>
 *   <li>{@code RelayMessage.deliver()} — messages accepted over SMTP with an outbound
 *       {@link com.mimecast.robin.smtp.session.Session}.</li>
 *   <li>{@code BotHelper.queueBotResponse()} — bot-generated responses that construct
 *       an outbound session in-process rather than receiving one over SMTP.</li>
 * </ul>
 * Extracting this into a helper keeps the two paths from diverging (the bot path
 * previously bypassed signing entirely, so bot replies went out unsigned).
 */
public final class DkimSigningHelper {

    private static final Logger log = LogManager.getLogger(DkimSigningHelper.class);

    private DkimSigningHelper() {
    }

    /**
     * Signs each envelope file in the session (replacing it on disk) with every key the
     * configured {@link DkimKeySource} returns for the envelope's sender domain. Idempotent per call: skips when DKIM signing is not enabled,
     * when the sender domain has no keys, or when the envelope has no file.
     *
     * @param relaySession Session whose envelope files should be signed prior to enqueue.
     * @throws IOException When the signing lookup or the signer fails, so the message is not queued unsigned;
     *                     a key that is missing, unreadable or invalid only leaves its signature out.
     */
    public static void applyDkimSignaturesIfEnabled(RelaySession relaySession) throws IOException {
        applyDkimSignaturesIfEnabled(relaySession, null);
    }

    /**
     * Signs each envelope file in the session, as {@link #applyDkimSignaturesIfEnabled(RelaySession)} does,
     * with the signer failing where a {@code DkimSigner} chaos header says.
     *
     * @param relaySession Session whose envelope files should be signed prior to enqueue.
     * @param chaosHeaders Chaos headers of the message, or null when chaos headers are disabled.
     * @throws IOException When the signing lookup or the signer fails, so the message is not queued unsigned;
     *                     a key that is missing, unreadable or invalid only leaves its signature out.
     */
    public static void applyDkimSignaturesIfEnabled(RelaySession relaySession, ChaosHeaders chaosHeaders) throws IOException {
        RspamdConfig rspamdConfig = Config.getServer().getRspamd();
        RspamdConfig.DkimSigningConfig signingConfig = rspamdConfig.getDkimSigning();
        if (!signingConfig.isEnabled()) return;

        DkimKeySource keySource = DkimSigningConfig.KEY_SOURCE_ROBIN_ADMIN.equals(signingConfig.getKeySource())
                ? RobinAdminDkimKeySource.getInstance(signingConfig.getRobinAdmin())
                : new FileDkimKeySource(signingConfig);

        // Resolve signer: plugin override takes precedence over config-based backend selection.
        DkimSigner signer = Factories.getDkimSigner();
        if (signer == null) {
            if ("native".equalsIgnoreCase(signingConfig.getBackend())) {
                signer = new NativeDkimSigner();
            } else {
                signer = new RspamdDkimSigner(rspamdConfig.getHost(), rspamdConfig.getPort());
            }
        }

        for (MessageEnvelope envelope : relaySession.getSession().getEnvelopes()) {
            if (envelope.getFile() == null) continue;
            File emailFile = new File(envelope.getFile());
            if (!emailFile.exists()) continue;

            String senderDomain = extractSenderDomain(envelope.getMail());
            if (senderDomain == null) continue;

            List<SigningKey> signingKeys;
            try {
                signingKeys = keySource.lookup(senderDomain);
            } catch (DkimLookupException e) {
                DkimSigningMetrics.incrementFailure(senderDomain, e.getReason());
                if (e.getReason() == Reason.KEY_UNAUTHORIZED) {
                    // Only an administrator can fix it, as a missing key: held, the message would only bounce later.
                    log.error("Sending without DKIM signatures for sender domain={} (selector unknown),"
                            + " its keys cannot be looked up: {}", senderDomain, e.getMessage());
                    continue;
                }
                // Sent unsigned, it could fail the domain's DMARC policy; refused, its sender retries it.
                throw new IOException("DKIM signing lookup failed for " + senderDomain + ": " + e.getMessage(), e);
            }
            log.debug("DKIM signing: {} option(s) for domain {}", signingKeys.size(), senderDomain);

            if (signingKeys.isEmpty()) continue;

            // Read the email once and sign all domain/selector pairs from the same buffer.
            byte[] emailBytes = Files.readAllBytes(emailFile.toPath());

            // A signer that is down or refuses fails the message as a failed lookup does, so its sender retries it.
            // A key that is missing, unreadable or invalid does not: only an administrator can fix it, and mail
            // held for it would wait out the retry schedule and bounce. That signature is left out instead.
            List<String> signatures = new ArrayList<>();
            Set<String> signedDomains = new LinkedHashSet<>();
            for (SigningKey signingKey : signingKeys) {
                String domain = signingKey.domain();
                String selector = signingKey.selector();
                String privateKey;
                try {
                    privateKey = privateKey(signingKey.pem().read(), signer);
                } catch (IOException | RuntimeException e) {
                    DkimSigningMetrics.incrementFailure(domain, Reason.KEY_MISSING);
                    log.error("Sending without the DKIM signature of domain={} selector={}, its key from {} is"
                            + " missing, unreadable or invalid: {}", domain, selector, signingKey.source(), describe(e));
                    continue;
                }
                Optional<String> sig;
                try {
                    if (isChaosFailed(chaosHeaders, domain)) {
                        throw new IOException("Signer failed by chaos header");
                    }
                    sig = signer.sign(emailBytes, domain, selector, privateKey);
                } catch (IOException | RuntimeException e) {
                    DkimSigningMetrics.incrementFailure(domain, Reason.SIGNER_FAILED);
                    throw new IOException("DKIM signing failed: domain=" + domain + " selector=" + selector
                            + ": " + e.getMessage(), e);
                }
                if (sig.isEmpty()) {
                    DkimSigningMetrics.incrementFailure(domain, Reason.SIGNER_FAILED);
                    throw new IOException("No DKIM signature returned: domain=" + domain + " selector=" + selector);
                }
                signatures.add(sig.get());
                signedDomains.add(domain.toLowerCase(Locale.ROOT));
                log.debug("DKIM signature obtained: domain={} selector={}", domain, selector);
            }

            if (!signatures.isEmpty()) {
                prependDkimSignatures(emailFile, emailBytes, signatures);
                signedDomains.forEach(DkimSigningMetrics::incrementSigned);
            }
        }
    }

    /**
     * Does a chaos header fail the signer for this signing domain.
     *
     * @param chaosHeaders Chaos headers of the message, or null.
     * @param domain       Signing domain.
     * @return Boolean.
     */
    private static boolean isChaosFailed(ChaosHeaders chaosHeaders, String domain) {
        if (chaosHeaders == null) {
            return false;
        }
        for (MimeHeader header : chaosHeaders.getByValue(ChaosHeaders.TARGET_DKIM_SIGNER)) {
            String target = header.getParameter("domain");
            if (target == null || target.equalsIgnoreCase(domain)) {
                log.info("Chaos header failing the DKIM signer for domain={}", domain);
                return true;
            }
        }
        return false;
    }

    /**
     * Describes why a key could not be read, without the key.
     */
    private static String describe(Exception e) {
        if (e instanceof NoSuchFileException) return "no such file";
        if (e instanceof AccessDeniedException) return "permission denied";
        return e.getMessage();
    }

    /**
     * Reads a PEM private key and returns the base64 content without PEM headers.
     * <p>A key the signer cannot use is refused here rather than left to the signer, which cannot
     * tell it apart from a fault that passes: Rspamd answers it with no signature, as it does when it fails.
     * The keys of a signer other than Robin's own are only checked to be base64.
     *
     * @param pem    PEM private key: PKCS8, or PKCS1 for Rspamd.
     * @param signer Signer the key is for.
     * @return Base64 key content (no PEM headers/footers, single line).
     * @throws IOException If the key is empty or the signer cannot use it.
     */
    static String privateKey(String pem, DkimSigner signer) throws IOException {
        String type = "PRIVATE KEY";
        StringBuilder content = new StringBuilder();
        for (String line : pem.lines().map(String::strip).toList()) {
            if (line.startsWith("-----BEGIN ") && line.endsWith("-----")) {
                type = line.substring("-----BEGIN ".length(), line.length() - "-----".length());
            } else if (!line.startsWith("-----")) {
                content.append(line);
            }
        }
        String key = content.toString();
        byte[] der;
        try {
            der = Base64.getDecoder().decode(key);
        } catch (IllegalArgumentException e) {
            throw new IOException("Key is not base64");
        }
        if (der.length == 0) {
            throw new IOException("Key is empty");
        }
        if (signer instanceof NativeDkimSigner) {
            requirePkcs8(type, der, "RSA");
        } else if (signer instanceof RspamdDkimSigner) {
            if ("RSA PRIVATE KEY".equals(type)) {
                // PKCS1, which Rspamd reads too: an ASN.1 sequence.
                if (der[0] != 0x30) throw new IOException("Key is not a PKCS1 RSA private key");
            } else {
                requirePkcs8(type, der, "RSA", "Ed25519");
            }
        }
        return key;
    }

    /**
     * Checks a key is a PKCS8 private key of one of the given algorithms.
     */
    private static void requirePkcs8(String type, byte[] der, String... algorithms) throws IOException {
        if (!"PRIVATE KEY".equals(type)) {
            throw new IOException("Key is a " + type + ", not a PKCS8 private key");
        }
        for (String algorithm : algorithms) {
            try {
                KeyFactory.getInstance(algorithm).generatePrivate(new PKCS8EncodedKeySpec(der));
                return;
            } catch (GeneralSecurityException e) {
                // Not a key of this algorithm; try the next.
            }
        }
        throw new IOException("Key is not a PKCS8 " + String.join(" or ", algorithms) + " private key");
    }

    /**
     * Prepends {@code DKIM-Signature} headers to the email file.
     * <p>The signed message replaces the file rather than being written into it: a queue file is a
     * hard link to the received message, shared by every relay session of that message, so writing
     * into it would sign the received message and every other session's file too.
     *
     * @param emailFile  Email file to replace with the signed message.
     * @param original   Original email content (already read from the file).
     * @param signatures List of DKIM-Signature header values (already RFC 5322 folded by Rspamd).
     * @throws IOException If the file cannot be written.
     */
    static void prependDkimSignatures(File emailFile, byte[] original, List<String> signatures) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (String sig : signatures) {
            sb.append("DKIM-Signature: ").append(sig).append("\r\n");
        }
        byte[] headers = sb.toString().getBytes(StandardCharsets.US_ASCII);
        byte[] combined = new byte[headers.length + original.length];
        System.arraycopy(headers, 0, combined, 0, headers.length);
        System.arraycopy(original, 0, combined, headers.length, original.length);
        Path target = emailFile.toPath();
        Path signed = Files.createTempFile(target.toAbsolutePath().getParent(), ".dkim-", ".tmp");
        try {
            Files.write(signed, combined);
            if (Files.getFileStore(signed).supportsFileAttributeView(PosixFileAttributeView.class)) {
                // A temporary file is readable by its owner alone; keep the permissions the file had.
                Files.setPosixFilePermissions(signed, Files.getPosixFilePermissions(target));
            }
            try {
                Files.move(signed, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(signed, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(signed);
        }
        log.debug("Prepended {} DKIM-Signature header(s) to {}", signatures.size(), emailFile.getName());
    }

    /**
     * Extracts the domain part from an email address.
     *
     * @param mail Email address (e.g., {@code "user@example.com"}).
     * @return Domain, or null if no {@code @} is present.
     */
    private static String extractSenderDomain(String mail) {
        if (mail == null) return null;
        int at = mail.lastIndexOf('@');
        return at >= 0 && at < mail.length() - 1 ? mail.substring(at + 1) : null;
    }
}
