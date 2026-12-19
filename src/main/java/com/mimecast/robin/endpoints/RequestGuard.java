package com.mimecast.robin.endpoints;

import com.sun.net.httpserver.Filter;
import com.sun.net.httpserver.HttpExchange;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Checks every request before its handler runs.
 *
 * <p>A request that changes state (any method but GET, HEAD and OPTIONS) is refused with 403 when it carries an
 * {@code Origin} other than the server it was sent to (see {@link RequestHosts#sameOrigin}), and with 415 when its body is plain text or form data, which
 * no endpoint reads. Browsers send those from any site without asking first, so a page could otherwise make a
 * visitor's browser call these endpoints. Clients that are not browsers, such as Robin Admin's server, send no
 * {@code Origin} and are not affected.
 *
 * <p>A request body is limited in size: one that declares a larger Content-Length is answered with 413
 * before a handler sees it, and one sent in chunks fails with {@link BodyTooLargeException} once it grows past
 * the limit, so no handler holds more than the limit in memory. Before the 413, the body is read and dropped
 * up to twice the limit, so a client still sending it gets the answer rather than a reset connection.
 */
class RequestGuard extends Filter {
    private static final Logger log = LogManager.getLogger(RequestGuard.class);

    private final long maxRequestBytes;
    private final RequestHosts hosts;

    /**
     * Constructs a new RequestGuard.
     *
     * @param maxRequestBytes Largest request body accepted, in bytes.
     * @param hosts           Checks of the names requests are addressed to.
     */
    RequestGuard(long maxRequestBytes, RequestHosts hosts) {
        this.maxRequestBytes = maxRequestBytes;
        this.hosts = hosts;
    }

    @Override
    public String description() {
        return "Refuses cross-site requests and limits request bodies";
    }

    @Override
    public void doFilter(HttpExchange exchange, Chain chain) throws IOException {
        if (changesState(exchange.getRequestMethod())) {
            if (!hosts.sameOrigin(exchange)) {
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
        long declared = declaredLength(exchange);
        exchange.setStreams(new LimitedInputStream(exchange.getRequestBody(), maxRequestBytes, declared), null);
        if (declared > maxRequestBytes) {
            log.warn("Refusing {} {} from {}: body over {} bytes",
                    exchange.getRequestMethod(), exchange.getRequestURI().getPath(), exchange.getRemoteAddress(), maxRequestBytes);
            sendTooLarge(exchange);
            return;
        }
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
     * <p>A client still sending its body when the connection closes, such as Node's fetch, sees the connection
     * reset rather than the answer. So the rest of the body is read and dropped first, up to as much again as the
     * limit; a longer one is cut off.
     *
     * @param exchange HTTP exchange.
     * @throws IOException If an I/O error occurs.
     */
    static void sendTooLarge(HttpExchange exchange) throws IOException {
        if (exchange.getRequestBody() instanceof LimitedInputStream body) {
            body.drain();
        }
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
     * Rethrows the body size failure behind an error, if any, so this guard answers it with 413.
     * <p>For handlers that answer other I/O errors themselves, as a request body that is too large is
     * not a bad request.
     *
     * @param e Error a handler caught.
     * @throws BodyTooLargeException If the error is, or was caused by, a body over the limit.
     */
    static void rethrowTooLarge(Throwable e) throws BodyTooLargeException {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof BodyTooLargeException tooLarge) {
                throw tooLarge;
            }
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
        private final long declared;
        private long count;

        LimitedInputStream(InputStream in, long limit, long declared) {
            super(in);
            this.limit = limit;
            this.declared = declared;
        }

        /**
         * Reads and drops the rest of the body, unless it is longer than twice the limit.
         */
        void drain() {
            if (declared > 2 * limit) {
                return;
            }
            byte[] buffer = new byte[65536];
            try {
                int read;
                while (count < 2 * limit
                        && (read = in.read(buffer, 0, (int) Math.min(buffer.length, 2 * limit - count))) != -1) {
                    count += read;
                }
            } catch (IOException e) {
                log.debug("Stopped reading a refused body: {}", e.getMessage());
            }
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
                // Before a handler closes the stream, so the 413 still reaches the client.
                drain();
                throw new BodyTooLargeException(limit);
            }
        }
    }
}
