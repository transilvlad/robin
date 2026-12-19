package com.mimecast.robin.scanners.rbl;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.xbill.DNS.TextParseException;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * RBL (Realtime Blackhole List) Checker.
 *
 * <p>This utility class provides methods to check if an IP address is listed in RBL services.
 * It supports checking against multiple RBL providers in parallel and provides timeout functionality.
 *
 * <p>Usage example:
 * <pre>
 * String ip = "192.168.1.1";
 * List<String> rbls = List.of("zen.spamhaus.org", "bl.spamcop.net");
 * List<RblResult> results = RblChecker.checkIpAgainstRbls(ip, rbls);
 * for (RblResult result : results) {
 *     if (result.isListed()) {
 *         System.out.println(ip + " is listed in " + result.getRblProvider());
 *     }
 * }
 * </pre>
 */
public class RblChecker {
    private static final Logger log = LogManager.getLogger(RblChecker.class);
    private static final int DEFAULT_TIMEOUT_SECONDS = 5;

    /**
     * Result cache TTL and size bound.
     * <p>Repeat connections from the same IP would otherwise re-query every RBL,
     * adding DNS round trips to every SMTP greeting.
     */
    private static final int CACHE_MAX_ENTRIES = 10000;
    private static final long CACHE_TTL_MILLIS = TimeUnit.MINUTES.toMillis(30);

    /**
     * Cached RBL results with expiry.
     */
    private record CachedResult(List<RblResult> results, long expiresAtMillis) {
    }

    /**
     * LRU cache of RBL results keyed by IP and provider list.
     * <p>Both listed and clean results are cached; failed lookups, and RBLs refusing them, are not.
     */
    @SuppressWarnings("serial")
    private static final Map<String, CachedResult> CACHE = Collections.synchronizedMap(
            new LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedResult> eldest) {
                    return size() > CACHE_MAX_ENTRIES;
                }
            });

    /**
     * Shared executor for parallel RBL queries.
     * <p>Virtual threads, so slow or hung lookups from some connections never queue
     * the lookups of others behind a fixed number of threads.
     */
    private static final ExecutorService RBL_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    /**
     * Check if an IP address is listed in multiple RBL services.
     *
     * @param ip           The IP address to check
     * @param rblProviders List of RBL provider domains
     * @return List of RBL check results
     */
    public static List<RblResult> checkIpAgainstRbls(String ip, List<String> rblProviders) {
        return checkIpAgainstRbls(ip, rblProviders, DEFAULT_TIMEOUT_SECONDS);
    }

    /**
     * Check if an IP address is listed in multiple RBL services with a specified timeout.
     * <p>Providers are queried in parallel. Lookups still running when the timeout expires are
     * interrupted and reported as failed; the answers that did arrive are kept.
     *
     * @param ip             The IP address to check
     * @param rblProviders   List of RBL provider domains
     * @param timeoutSeconds Timeout in seconds for all RBL queries
     * @return List of RBL check results
     */
    public static List<RblResult> checkIpAgainstRbls(String ip, List<String> rblProviders, int timeoutSeconds) {
        if (ip == null || ip.isEmpty() || rblProviders == null || rblProviders.isEmpty()) {
            return Collections.emptyList();
        }

        // Serve from cache if a fresh result exists for this IP and provider list.
        String cacheKey = ip + "|" + String.join(",", rblProviders);
        CachedResult cached = CACHE.get(cacheKey);
        if (cached != null && cached.expiresAtMillis() > System.currentTimeMillis()) {
            log.debug("RBL cache hit for {}", ip);
            return cached.results();
        }

        try {
            // Lookups still running at the timeout are interrupted, so they never outlive this check.
            List<Callable<RblResult>> checks = rblProviders.stream()
                    .<Callable<RblResult>>map(rbl -> () -> checkIpAgainstRbl(ip, rbl))
                    .toList();
            List<Future<RblResult>> futures = RBL_EXECUTOR.invokeAll(checks, timeoutSeconds, TimeUnit.SECONDS);

            // Keep the answers that arrived, so a slow provider does not discard a listing from another.
            List<RblResult> results = new ArrayList<>(futures.size());
            List<String> timedOut = new ArrayList<>();
            for (int i = 0; i < futures.size(); i++) {
                String rbl = rblProviders.get(i);
                if (futures.get(i).isCancelled()) {
                    timedOut.add(rbl);
                    results.add(new RblResult(ip, rbl, false, Collections.emptyList(), true));
                } else {
                    results.add(futures.get(i).get());
                }
            }
            if (!timedOut.isEmpty()) {
                log.warn("RBL checks of {} timed out after {} seconds: {}", ip, timeoutSeconds, timedOut);
            }

            // Cache completed lookups only; timeouts and failures are retried on next connection.
            if (results.stream().noneMatch(RblResult::isFailed)) {
                CACHE.put(cacheKey, new CachedResult(results, System.currentTimeMillis() + CACHE_TTL_MILLIS));
            }

            return results;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Collections.emptyList();
        } catch (Exception e) {
            log.error("Error checking IP against RBLs: {}", e.getMessage());
            return Collections.emptyList();
        }
    }

    /**
     * Check if an IP address is listed in a specific RBL service.
     *
     * @param ip          The IP address to check
     * @param rblProvider The RBL provider domain
     * @return RBL check result
     */
    public static RblResult checkIpAgainstRbl(String ip, String rblProvider) {
        try {
            String reversedIp = reverseIp(ip);
            String lookupDomain = reversedIp + "." + rblProvider;

            log.debug("Checking {} against RBL {}", ip, rblProvider);

            BlocklistAnswer answer = BlocklistAnswer.query(lookupDomain, rblProvider);
            if (answer.listed()) {
                log.debug("{} is listed in {} with responses: {}", ip, rblProvider, answer.addresses());
            }

            return new RblResult(ip, rblProvider, answer.listed(), answer.addresses(), answer.failed());

        } catch (TextParseException e) {
            log.warn("Invalid lookup format for IP {} against {}: {}", ip, rblProvider, e.getMessage());
            return new RblResult(ip, rblProvider, false, Collections.emptyList(), true);
        } catch (Exception e) {
            log.error("Error checking {} against {}: {}", ip, rblProvider, e.getMessage());
            return new RblResult(ip, rblProvider, false, Collections.emptyList(), true);
        }
    }

    /**
     * Reverse an IP address for RBL lookup.
     * E.g., 192.168.0.1 becomes 1.0.168.192, and an IPv6 address becomes its 32 nibbles in reverse
     * order (RFC 5782), so 2001:db8::1 becomes 1.0.0.0. ... .8.b.d.0.1.0.0.2
     *
     * @param ip The IP address to reverse
     * @return The reversed IP address
     * @throws IllegalArgumentException If the IP address is invalid
     */
    public static String reverseIp(String ip) {
        if (ip == null || ip.isEmpty()) {
            throw new IllegalArgumentException("IP address cannot be null or empty");
        }

        // Validate IP format first
        if (!isValidIp(ip)) {
            throw new IllegalArgumentException("Invalid IP address format: " + ip);
        }

        if (ip.indexOf(':') >= 0) {
            InetAddress address = ipv6Literal(ip);
            if (!(address instanceof Inet6Address)) {
                // An IPv4-mapped IPv6 address, which is the IPv4 address.
                return reverseIp(address.getHostAddress());
            }
            byte[] bytes = address.getAddress();
            StringBuilder reversed = new StringBuilder(64);
            for (int i = bytes.length - 1; i >= 0; i--) {
                reversed.append(Character.forDigit(bytes[i] & 0x0F, 16)).append('.')
                        .append(Character.forDigit((bytes[i] >> 4) & 0x0F, 16)).append('.');
            }
            return reversed.substring(0, reversed.length() - 1);
        }

        try {
            // Split the IP into octets
            String[] octets = ip.split("\\.");
            if (octets.length != 4) {
                throw new IllegalArgumentException("IPv4 address must have exactly 4 octets: " + ip);
            }

            // Reverse the order of octets
            return octets[3] + "." + octets[2] + "." + octets[1] + "." + octets[0];

        } catch (Exception e) {
            if (e instanceof IllegalArgumentException) {
                throw e;
            }
            throw new IllegalArgumentException("Failed to process IP address: " + ip, e);
        }
    }

    /**
     * Check if an IP address is valid.
     *
     * @param ip The IP address to validate, IPv4 or IPv6
     * @return true if the IP address is valid, false otherwise
     */
    public static boolean isValidIp(String ip) {
        if (ip == null || ip.isEmpty()) {
            return false;
        }
        if (ip.indexOf(':') >= 0) {
            return ipv6Literal(ip) != null;
        }

        // Regex for IPv4 format (doesn't validate octet values)
        String ipv4Pattern = "^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$";
        if (!ip.matches(ipv4Pattern)) {
            return false;
        }

        // Validate each octet is between 0-255
        String[] octets = ip.split("\\.");
        for (String octet : octets) {
            int value = Integer.parseInt(octet);
            if (value < 0 || value > 255) {
                return false;
            }
        }

        return true;
    }

    /**
     * Parses an IPv6 address literal, without any DNS lookup.
     *
     * @param ip The address.
     * @return The address, or null when it is not an IPv6 literal.
     */
    private static InetAddress ipv6Literal(String ip) {
        // Only hexadecimal digits, colons and the dots of an embedded IPv4 address: never a host name.
        if (!ip.matches("^[0-9A-Fa-f:.]+$")) {
            return null;
        }
        try {
            return InetAddress.getByName(ip);
        } catch (UnknownHostException e) {
            return null;
        }
    }
}
