package com.mimecast.robin.smtp.security;

import com.google.common.net.InetAddresses;
import com.mimecast.robin.main.Config;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * Tracks connection state for DoS protection.
 *
 * <p>Static facade that delegates all operations to a {@link ConnectionStore}.
 * The default store is a {@link LocalConnectionStore} (in-process).
 * For clustered deployments, inject a {@link RedisConnectionStore} via {@link #setStore(ConnectionStore)}
 * during application startup.
 *
 * <p>All callers remain unchanged — the store selection is transparent.
 *
 * <p>IPv6 clients are tracked per network prefix of the server {@code ipv6PrefixLength}
 * setting. The default, 128, tracks each address, since large senders run many relays in
 * one /64; a shorter prefix such as 64 stops one client rotating addresses to evade per-IP
 * limits. IPv4 and IPv4-mapped IPv6 addresses are tracked per IPv4 address.
 *
 * @see LocalConnectionStore
 * @see RedisConnectionStore
 * @see ConnectionStoreFactory
 */
public final class ConnectionTracker {
    private static final Logger log = LogManager.getLogger(ConnectionTracker.class);

    private static volatile ConnectionStore store = new LocalConnectionStore();

    /**
     * Private constructor for utility class.
     */
    private ConnectionTracker() {
        throw new IllegalStateException("Utility class");
    }

    /**
     * Replaces the active {@link ConnectionStore}.
     * <p>Call this during application startup before any connections are accepted.
     *
     * @param s The store implementation to use.
     */
    public static void setStore(ConnectionStore s) {
        store = s;
    }

    /**
     * Records a new connection from the specified IP address.
     *
     * @param ipAddress The IP address establishing the connection.
     */
    public static void recordConnection(String ipAddress) {
        store.recordConnection(trackingKey(ipAddress));
    }

    /**
     * Records connection closure from the specified IP address.
     *
     * @param ipAddress The IP address closing the connection.
     */
    public static void recordDisconnection(String ipAddress) {
        store.recordDisconnection(trackingKey(ipAddress));
    }

    /**
     * Gets the current number of active connections for an IP address.
     *
     * @param ipAddress The IP address to check.
     * @return Number of active connections.
     */
    public static int getActiveConnections(String ipAddress) {
        return store.getActiveConnections(trackingKey(ipAddress));
    }

    /**
     * Gets the number of active connections on this node, across all IPs.
     *
     * @return This node's active connections.
     */
    public static int getNodeActiveConnections() {
        return store.getNodeActiveConnections();
    }

    /**
     * Gets the number of recent connections from an IP within the specified window.
     *
     * @param ipAddress     The IP address to check.
     * @param windowSeconds Time window in seconds.
     * @return Number of connections within window.
     */
    public static int getRecentConnectionCount(String ipAddress, int windowSeconds) {
        return store.getRecentConnectionCount(trackingKey(ipAddress), windowSeconds);
    }

    /**
     * Records bytes transferred for the specified IP.
     *
     * @param ipAddress The IP address.
     * @param bytes     Number of bytes transferred.
     */
    public static void recordBytesTransferred(String ipAddress, long bytes) {
        store.recordBytesTransferred(trackingKey(ipAddress), bytes);
    }

    /**
     * Clears all tracking data (for testing purposes).
     */
    public static void reset() {
        store.reset();
    }

    /**
     * Shuts down the active store (releases background resources).
     */
    public static void shutdown() {
        store.shutdown();
    }

    /**
     * Gets the tracking key for an IP address using the configured IPv6 prefix length.
     * <p>Callers that record a connection and later its disconnection should compute the key
     * once and pass it to both, so a configuration reload in between cannot split the count.
     * Passing a key back in returns it unchanged.
     *
     * @param ipAddress The client IP address or tracking key.
     * @return The tracking key.
     */
    public static String trackingKey(String ipAddress) {
        if (ipAddress == null || ipAddress.indexOf(':') < 0) {
            return ipAddress; // IPv4 needs no normalization.
        }
        return trackingKey(ipAddress, Config.getServer().getIpv6PrefixLength());
    }

    /**
     * Gets the tracking key for an IP address.
     * <p>IPv6 addresses are reduced to their network prefix in CIDR notation, for example
     * {@code 2001:db8:1:2::/64}. IPv4-mapped IPv6 addresses become plain IPv4 addresses.
     * IPv4 addresses, tracking keys and values that are not IP literals are returned unchanged.
     *
     * @param ipAddress        The client IP address.
     * @param ipv6PrefixLength IPv6 prefix length, clamped to 0-128.
     * @return The tracking key.
     */
    static String trackingKey(String ipAddress, int ipv6PrefixLength) {
        if (ipAddress == null || ipAddress.indexOf(':') < 0) {
            return ipAddress;
        }

        InetAddress address;
        try {
            address = InetAddresses.forString(ipAddress);
        } catch (IllegalArgumentException e) {
            return ipAddress;
        }
        if (address instanceof Inet4Address) {
            return address.getHostAddress();
        }

        int prefix = Math.max(0, Math.min(128, ipv6PrefixLength));
        byte[] bytes = address.getAddress();
        for (int i = 0; i < bytes.length; i++) {
            int bits = Math.max(0, Math.min(8, prefix - i * 8));
            bytes[i] &= (byte) (0xFF << (8 - bits));
        }
        try {
            return InetAddresses.toAddrString(InetAddress.getByAddress(bytes)) + "/" + prefix;
        } catch (UnknownHostException e) {
            return ipAddress;
        }
    }
}
