package com.mimecast.robin.signing;

import com.mimecast.robin.smtp.metrics.SmtpMetrics;

import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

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

    /**
     * Most sender domains the failures counter is tagged with.
     */
    static final int MAX_SENDER_DOMAINS = 1000;

    /**
     * The {@code domain} tag of failures for sender domains beyond {@link #MAX_SENDER_DOMAINS}.
     */
    static final String OTHER_DOMAINS = "other";

    private static final Set<String> SENDER_DOMAINS = ConcurrentHashMap.newKeySet();

    private DkimSigningMetrics() {
    }

    /**
     * Counts a copy of a message signed for a domain, once per relay session the message is sent in
     * and domain, however many selectors signed it.
     *
     * @param domain Signing domain ({@code d=}).
     */
    public static void incrementSigned(String domain) {
        SmtpMetrics.incrementTaggedCounter(SIGNED, "Number of message copies Robin signed, per signing domain",
                "DKIM signed counter", "domain", normalize(domain));
    }

    /**
     * Counts a signature that could not be made.
     *
     * @param domain Signing domain.
     * @param reason Why it could not be made.
     */
    public static void incrementFailure(String domain, Reason reason) {
        SmtpMetrics.incrementTaggedCounter(FAILURES,
                "Number of DKIM signatures Robin could not make, per domain and reason",
                "DKIM signing failure counter", "domain", normalize(domain), "reason", reason.getTag());
    }

    /**
     * Counts a signature that could not be made before a signing domain was known, under the sender domain.
     * <p>A sender domain is whatever MAIL FROM gives, so the counter is tagged with the first
     * {@value #MAX_SENDER_DOMAINS} of them; failures for any further one are counted together, as
     * {@value #OTHER_DOMAINS}, so that the counter cannot grow without bound.
     *
     * @param senderDomain Sender domain.
     * @param reason       Why it could not be made.
     */
    public static void incrementSenderFailure(String senderDomain, Reason reason) {
        String domain = normalize(senderDomain);
        if (!SENDER_DOMAINS.contains(domain)) {
            if (SENDER_DOMAINS.size() >= MAX_SENDER_DOMAINS) {
                domain = OTHER_DOMAINS;
            } else {
                SENDER_DOMAINS.add(domain);
            }
        }
        incrementFailure(domain, reason);
    }

    /**
     * Forget the sender domains the failures counter is tagged with (for testing purposes).
     */
    static void resetSenderDomains() {
        SENDER_DOMAINS.clear();
    }

    private static String normalize(String domain) {
        return domain == null ? "" : domain.toLowerCase(Locale.ROOT);
    }
}
