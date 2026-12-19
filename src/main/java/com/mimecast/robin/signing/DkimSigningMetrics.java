package com.mimecast.robin.signing;

import com.mimecast.robin.smtp.metrics.SmtpMetrics;

import java.util.Locale;

/**
 * DKIM signing Micrometer metrics.
 *
 * <p>Counts the messages Robin signs, and the signatures it could not make, per domain, so a domain
 * whose mail goes out unsigned or is held shows up without reading the logs.
 * <p>Uses a composite registry to write metrics to both Prometheus and Graphite simultaneously.
 */
public final class DkimSigningMetrics {
    static final String SIGNED = "robin.dkim.signed";
    static final String FAILURES = "robin.dkim.signing.failures";

    /**
     * Why a signature could not be made, the {@code reason} tag of the failures counter.
     */
    public enum Reason {
        /**
         * The key is missing, unreadable or invalid; the message goes without that signature.
         */
        KEY_MISSING("key_missing"),
        /**
         * Robin Admin refused Robin's API key; the message goes without the domain's signature.
         */
        KEY_UNAUTHORIZED("key_unauthorized"),
        /**
         * The signer answered without a signature; the message goes without that signature.
         */
        SIGNER_DECLINED("signer_declined"),
        /**
         * The signer failed or timed out; the message is deferred.
         */
        SIGNER_FAILED("signer_failed"),
        /**
         * The signing lookup's database or Robin Admin could not answer; the message is deferred.
         */
        LOOKUP_FAILED("lookup_failed");

        private final String tag;

        Reason(String tag) {
            this.tag = tag;
        }

        /**
         * @return Value of the {@code reason} tag.
         */
        public String getTag() {
            return tag;
        }
    }

    private DkimSigningMetrics() {
    }

    /**
     * Counts a message signed for a domain, once per message and domain however many selectors signed it.
     *
     * @param domain Signing domain ({@code d=}).
     */
    public static void incrementSigned(String domain) {
        SmtpMetrics.incrementTaggedCounter(SIGNED, "Number of messages Robin signed, per signing domain",
                "DKIM signed counter", "domain", normalize(domain));
    }

    /**
     * Counts a signature that could not be made.
     *
     * @param domain Signing domain, or the sender domain when the failure came before one was known.
     * @param reason Why it could not be made.
     */
    public static void incrementFailure(String domain, Reason reason) {
        SmtpMetrics.incrementTaggedCounter(FAILURES,
                "Number of DKIM signatures Robin could not make, per domain and reason",
                "DKIM signing failure counter", "domain", normalize(domain), "reason", reason.getTag());
    }

    private static String normalize(String domain) {
        return domain == null ? "" : domain.toLowerCase(Locale.ROOT);
    }
}
