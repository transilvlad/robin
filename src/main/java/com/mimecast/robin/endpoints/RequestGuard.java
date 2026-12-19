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

/**
 * Checks every request before its handler runs.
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
        return "Limits request bodies";
    }

    @Override
    public void doFilter(HttpExchange exchange, Chain chain) throws IOException {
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
        byte[] bytes = "Request body too large".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        exchange.getResponseHeaders().set("Connection", "close");
        exchange.sendResponseHeaders(413, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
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
