package com.mimecast.robin.config.server;

import com.mimecast.robin.config.BasicConfig;
import com.mimecast.robin.util.Magic;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Endpoint authentication configuration.
 *
 * <p>This class provides type safe access to endpoint authentication configuration
 * for service and API endpoints. It supports both basic and bearer authentication
 * types similar to webhook authentication.
 *
 * <p>IP allow lists can be configured to bypass authentication for specific addresses
 * or CIDR blocks.
 */
@SuppressWarnings("unchecked")
public class EndpointConfig extends BasicConfig {

    /**
     * Default number of workers serving requests.
     */
    public static final int DEFAULT_THREADS = 16;

    /**
     * Default number of requests that may wait for a worker.
     */
    public static final int DEFAULT_QUEUE = 64;

    /**
     * Default largest request body, in bytes: a message at the default size limit with room for
     * multipart or JSON encoding.
     */
    public static final long DEFAULT_MAX_REQUEST_BYTES = 26214400L;

    /**
     * Constructs a new EndpointConfig instance with given map.
     *
     * @param map Configuration map.
     */
    public EndpointConfig(Map<String, Object> map) {
        super(map);
    }

    /**
     * Gets the port number for this endpoint.
     *
     * @param defaultPort Default port to use if not configured.
     * @return Port number.
     */
    public int getPort(int defaultPort) {
        return Math.toIntExact(getLongProperty("port", (long) defaultPort));
    }

    /**
     * Gets the number of workers serving requests.
     * <p>A slow client holds one worker until it finishes or times out, so the others keep serving.
     *
     * @return Workers (default: 16).
     */
    public int getThreads() {
        return Math.toIntExact(getLongProperty("threads", DEFAULT_THREADS, 1, 1024));
    }

    /**
     * Gets the number of requests that may wait for a worker; further connections are closed.
     *
     * @return Queued requests (default: 64).
     */
    public int getQueue() {
        return Math.toIntExact(getLongProperty("queue", DEFAULT_QUEUE, 1, 65536));
    }

    /**
     * Gets the largest request body accepted; a larger one is answered with 413.
     *
     * @return Bytes (default: 26214400, 25 MiB).
     */
    public long getMaxRequestBytes() {
        return getLongProperty("maxRequestBytes", DEFAULT_MAX_REQUEST_BYTES, 1024, 1073741824L);
    }

    /**
     * Gets authentication type (none, basic, bearer).
     *
     * @return Auth type string.
     */
    public String getAuthType() {
        return getStringProperty("authType", "basic");
    }

    /**
     * Gets authentication value (username:password for basic, token for bearer).
     *
     * @return Auth value string.
     */
    public String getAuthValue() {
        return getStringProperty("authValue", "");
    }

    /**
     * Gets IP addresses or CIDR blocks that are allowed without authentication.
     *
     * @return List of IP addresses or CIDR blocks.
     */
    public List<String> getAllowList() {
        if (map.containsKey("allowList")) {
            Object value = map.get("allowList");
            if (value instanceof List) {
                return (List<String>) value;
            }
        }
        return new ArrayList<>();
    }

    /**
     * Gets host names, without ports, the endpoint is reached by besides IP addresses, localhost and names without
     * dots: requests served without credentials must be addressed to one, and a browser's Origin may be one.
     *
     * @return List of host names.
     */
    public List<String> getAllowedHosts() {
        Object value = map.get("allowedHosts");
        List<String> hosts = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object item : list) {
                if (item != null) {
                    hosts.add(String.valueOf(item));
                }
            }
        }
        return hosts;
    }

    /**
     * Checks if authentication is asked for but has nothing to check against: an authType other than none is set
     * and authValue is blank, as when a secret it names did not resolve, or still holds a variable, as when
     * one it names is not set.
     * <p>An endpoint so configured would otherwise serve everyone without authentication, or anyone who
     * gives the name of the variable.
     *
     * @return True if authType is set to other than none and authValue is blank or holds a variable.
     */
    public boolean isAuthValueMissing() {
        return hasProperty("authType") && !"none".equalsIgnoreCase(getAuthType())
                && (getAuthValue().isBlank() || Magic.hasMagicVariable(getAuthValue()));
    }

    /**
     * Checks if authentication is enabled.
     *
     * @return True if authentication is enabled, false otherwise.
     */
    public boolean isAuthEnabled() {
        String authType = getAuthType();
        String authValue = getAuthValue();
        return authType != null && !authType.equalsIgnoreCase("none")
                && authValue != null && !authValue.isEmpty();
    }
}
