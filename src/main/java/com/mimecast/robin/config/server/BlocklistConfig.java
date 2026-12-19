package com.mimecast.robin.config.server;

import com.mimecast.robin.smtp.security.WhitelistMatcher;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Configuration class for connection blocklist settings.
 * <p>This class provides type-safe access to IP/CIDR blocklist configuration
 * that is used to immediately reject connections from specific IP addresses or networks.
 */
public class BlocklistConfig {
    private final Map<String, Object> map;

    /**
     * Constructs a new BlocklistConfig instance.
     *
     * @param map Configuration map.
     */
    public BlocklistConfig(Map<String, Object> map) {
        this.map = map != null ? map : Collections.emptyMap();
    }

    /**
     * Check if connection blocking is enabled.
     *
     * @return true if connection blocking is enabled, false otherwise.
     */
    public boolean isEnabled() {
        return map.containsKey("enabled") && (Boolean) map.get("enabled");
    }

    /**
     * Get the list of IP addresses and CIDR blocks to block.
     * Supports both IPv4 and IPv6 addresses and CIDR notation.
     *
     * @return List of IP addresses/CIDR blocks to block.
     */
    @SuppressWarnings("unchecked")
    public List<String> getEntries() {
        if (map.containsKey("entries")) {
            return (List<String>) map.get("entries");
        }
        return Collections.emptyList();
    }

    /**
     * Validates the entries of an enabled list, so that one that would match no client stops
     * startup or a reload instead of being left out.
     *
     * @throws IllegalArgumentException If an entry is not an IP address or CIDR block.
     */
    public void validate() {
        if (!isEnabled()) return;
        for (Object entry : getEntries()) {
            try {
                WhitelistMatcher.Block.parse(String.valueOf(entry));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("entries: " + e.getMessage(), e);
            }
        }
    }
}
