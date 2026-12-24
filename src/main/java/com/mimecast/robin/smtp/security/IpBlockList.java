package com.mimecast.robin.smtp.security;

import com.google.common.net.InetAddresses;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;

/**
 * Matches IP addresses against a configured list of IP addresses and CIDR blocks.
 * <p>Entries are parsed once per configuration snapshot with {@link WhitelistMatcher.Block#parse(String)}
 * and reused for every connection, so the accept thread never parses entries or resolves host names.
 * Host names and malformed entries are skipped with one warning when the list is parsed.
 * <p>This class is thread-safe.
 */
public final class IpBlockList {
    private static final Logger log = LogManager.getLogger(IpBlockList.class);

    private final String name;
    private volatile Parsed parsed = new Parsed(null, List.of());

    /**
     * Parsed entries and the configuration list they came from.
     */
    private record Parsed(List<String> source, List<Entry> entries) {
    }

    /**
     * A configured entry and its parsed block.
     */
    private record Entry(String entry, WhitelistMatcher.Block block) {
    }

    /**
     * Constructs a new IpBlockList.
     *
     * @param name List name used in log messages.
     */
    public IpBlockList(String name) {
        this.name = name;
    }

    /**
     * Finds the first entry matching an IP address.
     *
     * @param ipAddress The IP address literal to check.
     * @param entries   The configured entries.
     * @return The matching entry, or {@code null} if none matches or the address is invalid.
     */
    public String match(String ipAddress, List<String> entries) {
        InetAddress address;
        try {
            address = InetAddresses.forString(ipAddress);
        } catch (IllegalArgumentException e) {
            log.warn("Failed to parse IP address: {}", ipAddress);
            return null;
        }

        for (Entry entry : parse(entries)) {
            if (entry.block().contains(address)) {
                return entry.entry();
            }
        }
        return null;
    }

    /**
     * Gets the parsed entries of a configuration list, parsing it if it changed.
     *
     * @param entries The configured entries.
     * @return Parsed entries.
     */
    private List<Entry> parse(List<String> entries) {
        Parsed current = parsed;
        if (current.source() != entries) {
            List<Entry> blocks = new ArrayList<>(entries.size());
            for (Object entry : entries) {
                if (WhitelistMatcher.Block.isEmpty(entry)) {
                    continue;
                }
                String value = String.valueOf(entry).trim();
                try {
                    blocks.add(new Entry(value, WhitelistMatcher.Block.parse(value)));
                } catch (IllegalArgumentException e) {
                    log.warn("Ignoring {} entry: {}", name, e.getMessage());
                }
            }
            current = new Parsed(entries, List.copyOf(blocks));
            parsed = current;
        }
        return current.entries();
    }
}
