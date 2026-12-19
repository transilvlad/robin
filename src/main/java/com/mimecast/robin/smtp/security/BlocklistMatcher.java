package com.mimecast.robin.smtp.security;

import com.mimecast.robin.config.server.BlocklistConfig;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.List;

/**
 * Utility class for efficiently matching IP addresses against a blocklist.
 * <p>Supports both individual IP addresses and CIDR notation for network blocks.
 * <p>Entries must be IP literals; host names are ignored with a warning.
 * <p>This class is thread-safe and designed to work with config auto-reload.
 */
public class BlocklistMatcher {
    private static final Logger log = LogManager.getLogger(BlocklistMatcher.class);

    /**
     * Parsed blocklist entries, refreshed when the configuration is reloaded.
     */
    private static final IpBlockList BLOCKS = new IpBlockList("blocklist");

    /**
     * Checks if the given IP address is in the blocklist.
     * <p>Entries are parsed once per configuration snapshot to support config auto-reload.
     *
     * @param ipAddress The IP address to check (as a string).
     * @param config    The blocklist configuration.
     * @return true if the IP address is blocked, false otherwise.
     */
    public static boolean isBlocked(String ipAddress, BlocklistConfig config) {
        // If blocklist is not enabled, don't block anything
        if (!config.isEnabled()) {
            return false;
        }

        List<String> entries = config.getEntries();
        if (entries == null || entries.isEmpty() || ipAddress == null) {
            return false;
        }

        String entry = BLOCKS.match(ipAddress, entries);
        if (entry != null) {
            log.info("Blocked connection from {} (matched blocklist entry: {})", ipAddress, entry);
            return true;
        }

        return false;
    }
}
