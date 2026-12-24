package com.mimecast.robin.config.server;

import com.mimecast.robin.smtp.security.WhitelistMatcher;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Configuration class for connection whitelist settings.
 * <p>This class provides type-safe access to IP/CIDR whitelist configuration
 * that is used to grant trusted IP addresses a bypass from DoS limits, rate
 * limiting, and RBL checks.
 */
public class WhitelistConfig {
    private final Map<String, Object> map;

    /**
     * Constructs a new WhitelistConfig instance.
     *
     * @param map Configuration map.
     */
    public WhitelistConfig(Map<String, Object> map) {
        this.map = map != null ? map : Collections.emptyMap();
    }

    /**
     * Check if connection whitelisting is enabled.
     *
     * @return true if connection whitelisting is enabled, false otherwise.
     * @throws IllegalArgumentException Enabled flag is not a boolean.
     */
    public boolean isEnabled() {
        Object enabled = map.get("enabled");
        if (enabled != null && !(enabled instanceof Boolean)) {
            throw new IllegalArgumentException("enabled must be true or false: " + enabled);
        }
        return Boolean.TRUE.equals(enabled);
    }

    /**
     * Get the list of trusted IP addresses and CIDR blocks.
     * Supports both IPv4 and IPv6 addresses and CIDR notation.
     *
     * @return List of trusted IP addresses/CIDR blocks.
     * @throws IllegalArgumentException Entries are not a list.
     */
    @SuppressWarnings("unchecked")
    public List<String> getEntries() {
        Object entries = map.get("entries");
        if (entries != null && !(entries instanceof List)) {
            throw new IllegalArgumentException("entries must be a list: " + entries);
        }
        return entries != null ? (List<String>) entries : Collections.emptyList();
    }

    /**
     * Validates the entries of an enabled list, so that one that would match no client stops
     * startup or a reload instead of being left out.
     *
     * @throws IllegalArgumentException If an entry is not an IP address or CIDR block, or a setting is of the wrong type.
     */
    public void validate() {
        if (!isEnabled()) return;
        List<String> entries = getEntries();
        try {
            WhitelistMatcher.Block.parseAll(entries);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("entries: " + e.getMessage(), e);
        }
    }
}
