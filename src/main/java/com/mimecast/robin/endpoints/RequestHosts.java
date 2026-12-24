package com.mimecast.robin.endpoints;

import com.sun.net.httpserver.HttpExchange;
import org.apache.commons.lang3.StringUtils;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Judges the names a request was addressed to, against an endpoint's {@code allowedHosts}.
 * <p>Two checks use them:
 * <ul>
 *   <li>{@link #sameOrigin}: a browser's {@code Origin} must be this server, as told by {@code Host}, or by
 *   {@code X-Forwarded-Host}, {@code X-Forwarded-Port} or {@code Forwarded} from a reverse proxy, or be a listed
 *   host. This stops other sites making a visitor's browser change state here.</li>
 *   <li>{@link #safeHost}: a request served without credentials must be addressed to an IP address,
 *   {@code localhost}, a name without dots such as a container name, or a listed host. A site can point its own name
 *   at this server's address (DNS rebinding) to read it from a visitor's browser, but its name always has dots and
 *   is not listed.</li>
 * </ul>
 */
final class RequestHosts {
    private final Set<String> allowedHosts;

    /**
     * Constructs request host checks.
     *
     * @param allowedHosts Host names, without ports, the endpoint is reached by besides addresses and local names.
     */
    RequestHosts(List<String> allowedHosts) {
        this.allowedHosts = allowedHosts.stream()
                .map(host -> host.trim().toLowerCase(Locale.ROOT))
                .filter(host -> !host.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    /**
     * Tells whether the Origin a request carries, if any, is this server.
     *
     * @param exchange HTTP exchange.
     * @return True when there is no Origin or it matches.
     */
    boolean sameOrigin(HttpExchange exchange) {
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        if (origin == null) {
            return true;
        }
        URI originUri;
        try {
            originUri = new URI(origin.trim());
        } catch (URISyntaxException e) {
            return false;
        }
        // Host and port are read from the authority: URI gives no host for a name with an underscore,
        // which a container can have.
        String authority = originUri.getRawAuthority();
        if (authority == null || authority.contains("@") || originUri.getScheme() == null) {
            return false;
        }
        String originHost = hostName(authority);
        String givenPort = portOf(authority);
        if (originHost.isEmpty() || givenPort != null && port(givenPort) == null) {
            return false;
        }
        if (allowedHosts.contains(originHost)) {
            return true;
        }
        int defaultPort = "https".equalsIgnoreCase(originUri.getScheme()) ? 443 : 80;
        int originPort = givenPort == null ? defaultPort : port(givenPort);

        // The server as the client named it: its port is the scheme's when none is given.
        if (matches(first(exchange, "Host"), null, defaultPort, originHost, originPort)) {
            return true;
        }
        // The server as a reverse proxy says the client named it. A proxy that gives no port is trusted on the host.
        Integer forwardedPort = port(first(exchange, "X-Forwarded-Port"));
        return matches(first(exchange, "X-Forwarded-Host"), forwardedPort, null, originHost, originPort)
                || matches(forwardedHost(exchange), forwardedPort, null, originHost, originPort);
    }

    /**
     * Tells whether a request is addressed to a name a rebinding site cannot use.
     *
     * @param exchange HTTP exchange.
     * @return True for no Host, an IP address, localhost, a name without dots, or a listed host.
     */
    boolean safeHost(HttpExchange exchange) {
        String authority = first(exchange, "Host");
        if (authority == null) {
            return true;
        }
        String host = hostName(authority);
        return host.isEmpty() || host.startsWith("[") || host.matches("[0-9.]+")
                || "localhost".equals(host) || host.endsWith(".localhost")
                || !host.contains(".") || allowedHosts.contains(host);
    }

    /**
     * Gets the host of the Host header, for logs.
     *
     * @param exchange HTTP exchange.
     * @return Host header, cut to the length of the longest host name, or an empty string.
     */
    static String host(HttpExchange exchange) {
        return StringUtils.abbreviate(StringUtils.defaultString(first(exchange, "Host")), 255);
    }

    /**
     * Matches an authority against the Origin.
     *
     * @param authority   Host and optional port, or null.
     * @param port        Port given apart from the authority, or null.
     * @param defaultPort Port when none is given, or null to match the host alone.
     */
    private static boolean matches(String authority, Integer port, Integer defaultPort, String originHost, int originPort) {
        if (authority == null || authority.isBlank() || !hostName(authority).equals(originHost)) {
            return false;
        }
        Integer given = port(portOf(authority));
        Integer expected = given != null ? given : port != null ? port : defaultPort;
        return expected == null || expected == originPort;
    }

    /**
     * Gets the host of the first {@code Forwarded} element.
     */
    private static String forwardedHost(HttpExchange exchange) {
        String forwarded = first(exchange, "Forwarded");
        if (forwarded == null) {
            return null;
        }
        for (String pair : forwarded.split(",")[0].split(";")) {
            String[] parts = pair.trim().split("=", 2);
            if (parts.length == 2 && "host".equalsIgnoreCase(parts[0].trim())) {
                return parts[1].trim().replace("\"", "");
            }
        }
        return null;
    }

    /**
     * Gets the first value of a header, the first of a comma separated list.
     */
    private static String first(HttpExchange exchange, String header) {
        String value = exchange.getRequestHeaders().getFirst(header);
        return value == null ? null : value.split(",", 2)[0].trim();
    }

    /**
     * Gets the host of an authority, lower case, keeping an IPv6 address in brackets.
     */
    static String hostName(String authority) {
        String value = authority.trim().toLowerCase(Locale.ROOT);
        if (value.startsWith("[")) {
            int end = value.indexOf(']');
            return end < 0 ? value : value.substring(0, end + 1);
        }
        int colon = value.lastIndexOf(':');
        return colon < 0 ? value : value.substring(0, colon);
    }

    private static String portOf(String authority) {
        String value = authority.trim();
        int bracket = value.lastIndexOf(']');
        int colon = value.lastIndexOf(':');
        return colon > bracket ? value.substring(colon + 1) : null;
    }

    private static Integer port(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
