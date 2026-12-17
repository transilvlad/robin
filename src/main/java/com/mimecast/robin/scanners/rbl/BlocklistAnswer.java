package com.mimecast.robin.scanners.rbl;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.xbill.DNS.Lookup;
import org.xbill.DNS.Record;
import org.xbill.DNS.TextParseException;
import org.xbill.DNS.Type;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * A DNS blocklist's answer to a query.
 * <p>A blocklist lists a name with an address in 127.0.0.0/8 (RFC 5782). Some answers look like
 * listings but are errors, and are read as a failed lookup instead:
 * <ul>
 *   <li>127.255.255.0/24: Spamhaus refusing the query, such as 127.255.255.254 for a query through a
 *   public resolver and 127.255.255.255 for too many queries;</li>
 *   <li>127.0.0.1: URIBL and SURBL refusing the query;</li>
 *   <li>any address outside 127.0.0.0/8: a resolver answering for a name that does not exist.</li>
 * </ul>
 * A lookup the resolver cannot answer, such as on a timeout or SERVFAIL, failed too. A failed lookup
 * lists nothing, and is not to be remembered as a clean result.
 *
 * @param listed    True when an answer is a listing.
 * @param failed    True when the lookup failed or the blocklist refused it.
 * @param addresses The addresses answered, errors included.
 */
record BlocklistAnswer(boolean listed, boolean failed, List<String> addresses) {
    private static final Logger log = LogManager.getLogger(BlocklistAnswer.class);

    // How often a blocklist failing lookups is logged, so an outage does not log every connection.
    private static final long WARN_MILLIS = TimeUnit.HOURS.toMillis(1);

    // When each blocklist's failures may be logged again, by blocklist and kind of failure.
    private static final Map<String, Long> WARN_AT = new ConcurrentHashMap<>();

    /**
     * Queries a blocklist.
     *
     * @param name     Name to look up, the blocklist's zone included.
     * @param provider The blocklist's zone, for messages.
     * @return The answer.
     * @throws TextParseException When the name is not a valid DNS name.
     */
    static BlocklistAnswer query(String name, String provider) throws TextParseException {
        Lookup lookup = new Lookup(name, Type.A);
        Record[] records = lookup.run();
        switch (lookup.getResult()) {
            case Lookup.SUCCESSFUL -> {
                List<String> addresses = new ArrayList<>();
                for (Record record : records) {
                    addresses.add(record.rdataToString());
                }
                return read(name, provider, addresses);
            }
            case Lookup.HOST_NOT_FOUND, Lookup.TYPE_NOT_FOUND -> {
                return new BlocklistAnswer(false, false, List.of());
            }
            default -> {
                if (warnDue(provider + " failed")) {
                    log.warn("Blocklist lookup {} failed: {}", name, lookup.getErrorString());
                }
                return new BlocklistAnswer(false, true, List.of());
            }
        }
    }

    /**
     * Reads the addresses a blocklist answered.
     *
     * @param name      Name looked up.
     * @param provider  The blocklist's zone.
     * @param addresses The addresses answered.
     * @return The answer.
     */
    static BlocklistAnswer read(String name, String provider, List<String> addresses) {
        if (addresses.stream().anyMatch(BlocklistAnswer::isListing)) {
            return new BlocklistAnswer(true, false, List.copyOf(addresses));
        }
        if (addresses.isEmpty()) {
            return new BlocklistAnswer(false, false, List.of());
        }
        if (warnDue(provider + " refused")) {
            log.warn("Blocklist {} answered {} with {}, an error code rather than a listing, so its lookups fail. "
                    + "Spamhaus refuses queries through public DNS resolvers: use a local recursive resolver",
                    provider, name, addresses);
        }
        return new BlocklistAnswer(false, true, List.copyOf(addresses));
    }

    /**
     * @param key A blocklist and kind of failure.
     * @return True when that failure was not logged within the last hour.
     */
    private static boolean warnDue(String key) {
        long now = System.currentTimeMillis();
        boolean[] due = {false};
        WARN_AT.compute(key, (k, at) -> {
            if (at != null && now < at) {
                return at;
            }
            due[0] = true;
            return now + WARN_MILLIS;
        });
        return due[0];
    }

    /**
     * @param address An address a blocklist answered.
     * @return True when it lists the name: in 127.0.0.0/8, but not 127.0.0.1 nor 127.255.255.0/24.
     */
    static boolean isListing(String address) {
        String[] octets = address.split("\\.");
        if (octets.length != 4 || !"127".equals(octets[0])) {
            return false;
        }
        return !"127.0.0.1".equals(address) && !address.startsWith("127.255.255.");
    }
}
