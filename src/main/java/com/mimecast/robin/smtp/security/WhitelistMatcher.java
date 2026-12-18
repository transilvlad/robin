package com.mimecast.robin.smtp.security;

import com.google.common.net.InetAddresses;
import com.mimecast.robin.config.server.WhitelistConfig;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;

/**
 * Utility class for matching IP addresses against a trusted whitelist.
 * <p>Supports both individual IP addresses and CIDR notation for network blocks.
 * <p>This class is thread-safe and designed to work with config auto-reload.
 */
public class WhitelistMatcher {
    private static final Logger log = LogManager.getLogger(WhitelistMatcher.class);

    /**
     * Checks if the given IP address is in the whitelist.
     * <p>This method creates a new matcher instance on each call to support config auto-reload.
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

        try {
            // Parse the incoming IP address.
            InetAddress address = InetAddress.getByName(ipAddress);

            // Check against each entry in the whitelist.
            for (String entry : entries) {
                if (matches(address, entry)) {
                    log.debug("Whitelisted connection from {} (matched entry: {})", ipAddress, entry);
                    return true;
                }
            }
        } catch (UnknownHostException e) {
            log.warn("Failed to parse IP address: {}", ipAddress);
            return false;
        }

        return false;
    }

    /**
     * Checks if an IP address matches a whitelist entry.
     * Supports both single IP addresses and CIDR notation.
     *
     * @param address The IP address to check.
     * @param entry   The whitelist entry (can be single IP or CIDR).
     * @return true if the address matches the entry, false otherwise.
     */
    static boolean matches(InetAddress address, String entry) {
        entry = entry.trim();

        try {
            // Check if entry contains CIDR notation.
            if (entry.contains("/")) {
                return matchesCIDR(address, entry);
            } else {
                // Simple IP address match.
                InetAddress entryAddress = InetAddress.getByName(entry);
                return address.equals(entryAddress);
            }
        } catch (Exception e) {
            log.warn("Failed to parse whitelist entry: {}", entry, e);
            return false;
        }
    }

    /**
     * Checks if an IP address matches a CIDR block.
     *
     * @param address The IP address to check.
     * @param cidr    The CIDR notation (e.g., "192.168.1.0/24").
     * @return true if the address is in the CIDR block, false otherwise.
     */
    private static boolean matchesCIDR(InetAddress address, String cidr) {
        try {
            String[] parts = cidr.split("/");
            if (parts.length != 2) {
                log.warn("Invalid CIDR notation: {}", cidr);
                return false;
            }

            InetAddress networkAddress = InetAddress.getByName(parts[0]);
            int prefixLength = Integer.parseInt(parts[1]);

            // Ensure both addresses are the same type (IPv4 or IPv6).
            byte[] addressBytes = address.getAddress();
            byte[] networkBytes = networkAddress.getAddress();

            if (addressBytes.length != networkBytes.length) {
                return false;
            }

            // Validate prefix length for IPv4 (0-32) or IPv6 (0-128).
            int maxPrefixLength = addressBytes.length * 8;
            if (prefixLength < 0 || prefixLength > maxPrefixLength) {
                log.warn("Invalid CIDR prefix length {} for address type (max {}): {}",
                        prefixLength, maxPrefixLength, cidr);
                return false;
            }

            return new Block(networkBytes, prefixLength).contains(address);
        } catch (Exception e) {
            log.warn("Failed to match CIDR: {}", cidr, e);
            return false;
        }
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
            int prefixLength;
            try {
                prefixLength = Integer.parseInt(parts[1]);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Not an IP address or CIDR block: " + entry, e);
            }
            if (prefixLength < 0 || prefixLength > network.length * 8) {
                throw new IllegalArgumentException("CIDR prefix length out of range: " + entry);
            }
            return new Block(network, prefixLength);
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
