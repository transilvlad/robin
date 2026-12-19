package com.mimecast.robin.endpoints;

import com.sun.net.httpserver.Filter;
import com.sun.net.httpserver.HttpExchange;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Checks every request before its handler runs.
 *
 * <p>A request that changes state (any method but GET, HEAD and OPTIONS) is refused with 403 when it carries an
 * {@code Origin} other than the server it was sent to, and with 415 when its body is plain text or form data, which
 * no endpoint reads. Browsers send those from any site without asking first, so a page could otherwise make a
 * visitor's browser call these endpoints. Clients that are not browsers, such as Robin Admin's server, send no
 * {@code Origin} and are not affected.
 *
 * <p>A request body is limited in size: one that declares a larger Content-Length is answered with 413
 * before it is read, and one sent in chunks fails with {@link BodyTooLargeException} once it grows past
 * the limit, so no handler holds more than the limit in memory.
 */
class RequestGuard extends Filter {
    private static final Logger log = LogManager.getLogger(RequestGuard.class);

    private final long maxRequestBytes;

    /**
     * Constructs a new RequestGuard.
     *
     * @param maxRequestBytes Largest request body accepted, in bytes.
     */
    RequestGuard(long maxRequestBytes) {
        this.maxRequestBytes = maxRequestBytes;
    }

    @Override
    public String description() {
        return "Refuses cross-site requests and limits request bodies";
    }

    @Override
    public void doFilter(HttpExchange exchange, Chain chain) throws IOException {
        if (changesState(exchange.getRequestMethod())) {
            if (!sameOrigin(exchange)) {
                log.warn("Refusing {} {} from {}: Origin {} is not this server",
                        exchange.getRequestMethod(), exchange.getRequestURI().getPath(), exchange.getRemoteAddress(),
                        exchange.getRequestHeaders().getFirst("Origin"));
                send(exchange, 403, "Cross-origin request refused");
                return;
            }
            if (hasBody(exchange) && isFormOrText(exchange.getRequestHeaders().getFirst("Content-Type"))) {
                send(exchange, 415, "Unsupported Content-Type: send application/json");
                return;
            }
        }
        if (declaredLength(exchange) > maxRequestBytes) {
            log.warn("Refusing {} {} from {}: body over {} bytes",
                    exchange.getRequestMethod(), exchange.getRequestURI().getPath(), exchange.getRemoteAddress(), maxRequestBytes);
            sendTooLarge(exchange);
            return;
        }
        exchange.setStreams(new LimitedInputStream(exchange.getRequestBody(), maxRequestBytes), null);
        try {
            chain.doFilter(exchange);
        } catch (BodyTooLargeException e) {
            if (exchange.getResponseCode() != -1) {
                throw e;
            }
            sendTooLarge(exchange);
        }
    }

    /**
     * Answers a request whose body is over the limit.
     *
     * @param exchange HTTP exchange.
     * @throws IOException If an I/O error occurs.
     */
    static void sendTooLarge(HttpExchange exchange) throws IOException {
        send(exchange, 413, "Request body too large");
    }

    /**
     * Refuses a request and closes the connection, as its body may not have been read.
     *
     * @param exchange HTTP exchange.
     * @param code     HTTP status code.
     * @param message  Reason.
     * @throws IOException If an I/O error occurs.
     */
    private static void send(HttpExchange exchange, int code, String message) throws IOException {
        byte[] bytes = message.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        exchange.getResponseHeaders().set("Connection", "close");
        exchange.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    /**
     * Tells whether a method changes state.
     *
     * @param method HTTP method.
     * @return False for GET, HEAD and OPTIONS.
     */
    private static boolean changesState(String method) {
        return !"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method) && !"OPTIONS".equalsIgnoreCase(method);
    }

    /**
     * Tells whether the Origin a request carries, if any, is the server it was sent to.
     * <p>The Origin's host and port must match the Host header, or the X-Forwarded-Host a reverse proxy adds;
     * a browser cannot set either on a cross-site request without the server allowing it first.
     *
     * @param exchange HTTP exchange.
     * @return True when there is no Origin or it matches.
     */
    static boolean sameOrigin(HttpExchange exchange) {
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
        if (originUri.getHost() == null || originUri.getScheme() == null) {
            return false;
        }
        int defaultPort = "https".equalsIgnoreCase(originUri.getScheme()) ? 443 : 80;
        int originPort = originUri.getPort() == -1 ? defaultPort : originUri.getPort();
        for (String header : new String[]{"Host", "X-Forwarded-Host"}) {
            String host = exchange.getRequestHeaders().getFirst(header);
            if (host == null || host.isBlank()) {
                continue;
            }
            try {
                URI hostUri = new URI("http://" + host.split(",")[0].trim());
                int hostPort = hostUri.getPort() == -1 ? defaultPort : hostUri.getPort();
                if (originUri.getHost().equalsIgnoreCase(hostUri.getHost()) && originPort == hostPort) {
                    return true;
                }
            } catch (URISyntaxException e) {
                // Not a host; try the next header.
            }
        }
        return false;
    }

    /**
     * Tells whether a request has a body.
     *
     * @param exchange HTTP exchange.
     * @return True when it declares a length above zero or is sent in chunks.
     */
    private static boolean hasBody(HttpExchange exchange) {
        return declaredLength(exchange) > 0 || exchange.getRequestHeaders().containsKey("Transfer-Encoding");
    }

    /**
     * Tells whether a Content-Type is plain text or a URL-encoded form, which a browser sends cross-site freely.
     *
     * @param contentType Content-Type header, or null.
     * @return True for text/plain and application/x-www-form-urlencoded.
     */
    private static boolean isFormOrText(String contentType) {
        if (contentType == null) {
            return false;
        }
        String type = contentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        return "text/plain".equals(type) || "application/x-www-form-urlencoded".equals(type);
    }

    /**
     * Gets the Content-Length the client declared.
     *
     * @param exchange HTTP exchange.
     * @return Declared length, or -1 when none was given.
     */
    private static long declaredLength(HttpExchange exchange) {
        String value = exchange.getRequestHeaders().getFirst("Content-Length");
        if (value == null) {
            return -1;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * Request body that is longer than the limit.
     */
    static class BodyTooLargeException extends IOException {
        BodyTooLargeException(long limit) {
            super("Request body over " + limit + " bytes");
        }
    }

    /**
     * Input stream that fails once more than a number of bytes were read.
     */
    private static final class LimitedInputStream extends FilterInputStream {
        private final long limit;
        private long count;

        LimitedInputStream(InputStream in, long limit) {
            super(in);
            this.limit = limit;
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0) {
                charge(1);
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) {
                charge(n);
            }
            return n;
        }

        @Override
        public long skip(long n) throws IOException {
            long skipped = super.skip(n);
            if (skipped > 0) {
                charge(skipped);
            }
            return skipped;
        }

        private void charge(long n) throws BodyTooLargeException {
            count += n;
            if (count > limit) {
                throw new BodyTooLargeException(limit);
            }
        }
    }
}
