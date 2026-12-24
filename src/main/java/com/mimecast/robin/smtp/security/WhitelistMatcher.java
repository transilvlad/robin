package com.mimecast.robin.smtp.security;

import com.google.common.net.InetAddresses;
import com.mimecast.robin.config.server.WhitelistConfig;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;

/**
 * Utility class for matching IP addresses against a trusted whitelist.
 * <p>Supports both individual IP addresses and CIDR notation for network blocks.
 * <p>Entries must be IP literals; host names are ignored with a warning.
 * <p>This class is thread-safe and designed to work with config auto-reload.
 */
public class WhitelistMatcher {
    private static final Logger log = LogManager.getLogger(WhitelistMatcher.class);

    /**
     * Parsed whitelist entries, refreshed when the configuration is reloaded.
     */
    private static final IpBlockList BLOCKS = new IpBlockList("whitelist");

    /**
     * Checks if the given IP address is in the whitelist.
     * <p>Entries are parsed once per configuration snapshot to support config auto-reload.
     *
     * @param ipAddress The IP address to check (as a string).
     * @param config    The whitelist configuration.
     * @return true if the IP address is whitelisted, false otherwise.
     */
    public static boolean isWhitelisted(String ipAddress, WhitelistConfig config) {
        // If whitelist is not enabled, no IPs are whitelisted.
        if (!config.isEnabled()) {
            return false;
        }

        if (ipAddress == null) {
            return false;
        }

        List<String> entries = config.getEntries();
        if (entries == null || entries.isEmpty()) {
            return false;
        }

        String entry = BLOCKS.match(ipAddress, entries);
        if (entry != null) {
            log.debug("Whitelisted connection from {} (matched entry: {})", ipAddress, entry);
            return true;
        }

        return false;
    }

    /**
     * An IP address or CIDR block, parsed once and never looked up in DNS.
     */
    public static final class Block {
        private final byte[] network;
        private final int prefixLength;

        private Block(byte[] network, int prefixLength) {
            this.network = network;
            this.prefixLength = prefixLength;
        }

        /**
         * Parses an IP address or CIDR block.
         *
         * @param entry An IP address, such as {@code 192.0.2.9}, or a CIDR block, such as {@code 10.0.0.0/24}.
         * @return The block; an address is a block of one.
         * @throws IllegalArgumentException If the entry is not an IP address, or its prefix length does not fit it.
         */
        public static Block parse(String entry) {
            String[] parts = entry.trim().split("/", -1);
            if (parts.length > 2 || !InetAddresses.isInetAddress(parts[0])) {
                throw new IllegalArgumentException("Not an IP address or CIDR block: " + entry);
            }
            byte[] network = InetAddresses.forString(parts[0]).getAddress();
            if (parts.length == 1) {
                return new Block(network, network.length * 8);
            }
            // Digits only: a sign is a typing mistake, not to be read as a wider block.
            if (!parts[1].matches("\\d{1,3}")) {
                throw new IllegalArgumentException("Not an IP address or CIDR block: " + entry);
            }
            int prefixLength = Integer.parseInt(parts[1]);
            if (parts[0].contains(":") && network.length == 4) {
                // An IPv4-mapped address is matched as the IPv4 address it maps, its prefix counted from there.
                prefixLength -= 96;
            }
            if (prefixLength < 0 || prefixLength > network.length * 8) {
                throw new IllegalArgumentException("CIDR prefix length out of range: " + entry);
            }
            return new Block(network, prefixLength);
        }

        /**
         * Parses the entries of a configured list.
         *
         * @param entries The configured entries.
         * @return The blocks of the entries that are not empty.
         * @throws IllegalArgumentException If an entry is not an IP address or CIDR block.
         */
        public static List<Block> parseAll(List<?> entries) {
            List<Block> blocks = new ArrayList<>(entries.size());
            for (Object entry : entries) {
                if (!isEmpty(entry)) {
                    blocks.add(parse(String.valueOf(entry)));
                }
            }
            return blocks;
        }

        /**
         * @param entry A configured entry.
         * @return True if the entry holds nothing, as a comma after the last entry of a list leaves.
         */
        static boolean isEmpty(Object entry) {
            return entry == null || String.valueOf(entry).isBlank();
        }

        /**
         * @param address An address.
         * @return True if the address is in this block, and of its family.
         */
        public boolean contains(InetAddress address) {
            byte[] bytes = address.getAddress();
            if (bytes.length != network.length) {
                return false;
            }
            int fullBytes = prefixLength / 8;
            for (int i = 0; i < fullBytes; i++) {
                if (bytes[i] != network[i]) {
                    return false;
                }
            }
            int remainingBits = prefixLength % 8;
            int mask = (0xFF << (8 - remainingBits)) & 0xFF;
            return remainingBits == 0 || (bytes[fullBytes] & mask) == (network[fullBytes] & mask);
        }
    }
}
