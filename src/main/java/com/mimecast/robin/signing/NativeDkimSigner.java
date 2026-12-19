package com.mimecast.robin.signing;

import org.apache.james.jdkim.DKIMSigner;
import org.apache.james.jdkim.exceptions.FailException;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.interfaces.RSAPrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.Optional;

/**
 * DKIM signer using Apache jDKIM — no external service required.
 * <p>
 * Signs with {@code rsa-sha256} using relaxed/simple canonicalization. Besides the identity
 * and content headers, the From header is signed once more than it occurs, so a second From
 * cannot be added without breaking the signature (RFC 6376 section 8.15). Keys shorter than
 * 1024 bits are refused (RFC 8301); keys shorter than 2048 bits are logged.
 * The private key must be PKCS8 DER content encoded as base64 (no PEM
 * headers, no whitespace), as {@link DkimSigningHelper} reads it from a PKCS8 PEM key.
 */
public class NativeDkimSigner implements DkimSigner {
    private static final Logger log = LogManager.getLogger(NativeDkimSigner.class);

    private static final String HEADER_PREFIX = "DKIM-Signature:";

    /**
     * Signed header fields. Absent fields are signed as empty, so they cannot be added later.
     */
    static final String SIGNED_HEADERS =
            "from:from:to:cc:reply-to:subject:date:message-id:mime-version:content-type";

    /**
     * Shortest RSA key accepted for signing, in bits.
     */
    static final int MIN_KEY_BITS = 1024;

    /**
     * RSA key length in bits below which signing logs a warning.
     */
    private static final int RECOMMENDED_KEY_BITS = 2048;

    @Override
    public Optional<String> sign(File emailFile, String domain, String selector, String privateKey) throws IOException {
        try (InputStream input = new BufferedInputStream(Files.newInputStream(emailFile.toPath()))) {
            return sign(input, domain, selector, privateKey);
        }
    }

    @Override
    public Optional<String> sign(byte[] emailBytes, String domain, String selector, String privateKey) throws IOException {
        return sign(new ByteArrayInputStream(emailBytes), domain, selector, privateKey);
    }

    private Optional<String> sign(InputStream emailStream, String domain, String selector, String privateKey) throws IOException {
        try {
            byte[] keyBytes = Base64.getDecoder().decode(privateKey);
            PrivateKey key = KeyFactory.getInstance("RSA")
                    .generatePrivate(new PKCS8EncodedKeySpec(keyBytes));
            int bits = ((RSAPrivateKey) key).getModulus().bitLength();
            if (bits < MIN_KEY_BITS) {
                throw new IOException("DKIM key for " + domain + " has " + bits + " bits, at least "
                        + MIN_KEY_BITS + " are required");
            }
            if (bits < RECOMMENDED_KEY_BITS) {
                log.warn("DKIM key for domain={} selector={} has {} bits; use at least {}",
                        domain, selector, bits, RECOMMENDED_KEY_BITS);
            }

            DKIMSigner signer = new DKIMSigner(
                    "v=1; a=rsa-sha256; c=relaxed/simple; d=" + domain + "; s=" + selector
                    + "; h=" + SIGNED_HEADERS + "; bh=; b=", key);

            String result = signer.sign(emailStream);

            if (result == null) {
                return Optional.empty();
            }

            // jDKIM returns "DKIM-Signature:<value>" — strip the field name to return only the value.
            if (result.regionMatches(true, 0, HEADER_PREFIX, 0, HEADER_PREFIX.length())) {
                return Optional.of(result.substring(HEADER_PREFIX.length()).trim());
            }

            return Optional.of(result);
        } catch (FailException e) {
            log.warn("Native DKIM signing failed for domain={} selector={}: {}", domain, selector, e.getMessage());
            return Optional.empty();
        } catch (Exception e) {
            throw new IOException("Native DKIM signing error for domain " + domain + ": " + e.getMessage(), e);
        }
    }
}
