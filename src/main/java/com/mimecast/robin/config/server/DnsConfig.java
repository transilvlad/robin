package com.mimecast.robin.config.server;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Configuration for the dnsjava resolver used by all DNS lookups in Robin
 * (RBL checks, MX resolution, DANE, FCrDNS, etc.).
 *
 * <p>When {@code servers} is empty, the JVM system resolver is used.
 * When one or more servers are listed, an {@code ExtendedResolver} is created
 * so that failed or timed-out queries are retried against the next server in
 * the list.
 *
 * <p>Example config block in {@code server.json5}:
 * <pre>
 * dns: {
 *   servers: ["127.0.0.1"],
 *   timeoutSeconds: 5,
 *   tcp: false,
 *   port: 53,
 *   mxImplicitFallbackEnabled: true,
 *   mxNullMxHardFailEnabled: true,
 *   mxAddressFamilyPreference: "ipv4_first"
 * }
 * </pre>
 */
public class DnsConfig {
    private final Map<String, Object> map;

    public DnsConfig(Map<String, Object> map) {
        this.map = map != null ? map : Collections.emptyMap();
    }

    /**
     * DNS server addresses to query.
     * Empty list means use the JVM system resolver (from {@code /etc/resolv.conf}).
     */
    @SuppressWarnings("unchecked")
    public List<String> getServers() {
        if (map.containsKey("servers")) {
            return (List<String>) map.get("servers");
        }
        return Collections.emptyList();
    }

    /**
     * Per-query timeout in seconds. Default: 5.
     */
    public int getTimeoutSeconds() {
        return map.containsKey("timeoutSeconds")
                ? ((Number) map.get("timeoutSeconds")).intValue()
                : 5;
    }

    /**
     * Force TCP for all DNS queries instead of UDP.
     * Useful when UDP responses are truncated or for debugging.
     * Default: false.
     */
    public boolean isTcp() {
        return map.containsKey("tcp") && (Boolean) map.get("tcp");
    }

    /**
     * DNS server port. Default: 53.
     * Override when using a resolver on a non-standard port (e.g. unbound on 5353).
     */
    public int getPort() {
        return map.containsKey("port")
                ? ((Number) map.get("port")).intValue()
                : 53;
    }

    /**
     * Whether the shared dnsjava response cache is enabled. Default: true.
     * Disable only for debugging — without caching every DNS lookup hits the network.
     */
    public boolean isCacheEnabled() {
        return !map.containsKey("cacheEnabled") || (Boolean) map.get("cacheEnabled");
    }

    /**
     * Maximum number of entries, answers and negative answers alike, in the shared cache. Default: 0 (dnsjava default).
     * Tune this on high-traffic servers where memory is constrained.
     * 0 means use the dnsjava built-in default.
     */
    public int getCacheMaxEntries() {
        return map.containsKey("cacheMaxEntries")
                ? ((Number) map.get("cacheMaxEntries")).intValue()
                : 0;
    }

    /**
     * Longest time, in seconds, the shared cache keeps a negative (NXDOMAIN / NODATA) answer, which otherwise
     * stays for the zone's negative TTL. Default: 0 (no limit).
     * <p>Read from {@code cacheMaxNegativeSeconds}, or from its former name {@code cacheMaxNegativeEntries},
     * which was never a number of entries.
     */
    public int getCacheMaxNegativeSeconds() {
        Object value = map.containsKey("cacheMaxNegativeSeconds")
                ? map.get("cacheMaxNegativeSeconds")
                : map.get("cacheMaxNegativeEntries");
        return value instanceof Number number ? number.intValue() : 0;
    }

    /**
     * Enables RFC 5321 implicit MX fallback when no MX records are present.
     * When enabled, delivery can fall back to A/AAAA lookup for the recipient domain.
     * Default: true.
     */
    public boolean isMxImplicitFallbackEnabled() {
        return !map.containsKey("mxImplicitFallbackEnabled") || (Boolean) map.get("mxImplicitFallbackEnabled");
    }

    /**
     * Honors RFC 7505 Null MX semantics.
     * When enabled and a domain publishes "MX 0 .", the domain is treated as non-deliverable
     * and no implicit A/AAAA fallback is attempted.
     * Default: true.
     */
    public boolean isMxNullMxHardFailEnabled() {
        return !map.containsKey("mxNullMxHardFailEnabled") || (Boolean) map.get("mxNullMxHardFailEnabled");
    }

    /**
     * Trust AD assertions from an operator-controlled DNSSEC-validating resolver.
     * Never enable for an unauthenticated public/system DNS transport.
     */
    public boolean isTrustAuthenticatedData() {
        return Boolean.TRUE.equals(map.get("trustAuthenticatedData"));
    }

    /**
     * Preferred address family order when both A and AAAA records are available.
     * Accepted values:
     * <ul>
     *   <li>{@code ipv4_first} (default)</li>
     *   <li>{@code ipv6_first}</li>
     *   <li>{@code system}</li>
     * </ul>
     */
    public String getMxAddressFamilyPreference() {
        Object v = map.get("mxAddressFamilyPreference");
        if (v instanceof String s && !s.isBlank()) {
            return s.toLowerCase(java.util.Locale.ROOT);
        }
        return "ipv4_first";
    }
}
