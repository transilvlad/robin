package com.mimecast.robin.endpoints;

import com.mimecast.robin.config.server.EndpointConfig;
import com.mimecast.robin.smtp.session.Session;
import com.mimecast.robin.util.LogThrottle;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * Abstract base class for HTTP endpoints serving both API and service monitoring capabilities.
 *
 * <p>Provides common functionality including:
 * <ul>
 *   <li>HTTP server initialization with configurable port and authentication</li>
 *   <li>Response generation utilities for JSON, HTML, plain text, and binary content</li>
 *   <li>Resource file loading from classpath</li>
 *   <li>Favicon serving</li>
 * </ul>
 */
public abstract class HttpEndpoint {
    private static final Logger log = LogManager.getLogger(HttpEndpoint.class);

    /**
     * Logs a busy port at most once a minute.
     */
    private static final LogThrottle REJECTED_LOG = new LogThrottle(Duration.ofMinutes(1));

    static {
        // The JDK server reads these once, when the first server is made: a client that stalls while
        // sending its request, or while reading the answer, is cut off rather than holding a worker.
        // A -D setting on the command line wins.
        setDefaultProperty("sun.net.httpserver.maxReqTime", "60");
        setDefaultProperty("sun.net.httpserver.maxRspTime", "600");
    }

    /**
     * HTTP Authentication handler for securing endpoints.
     */
    protected HttpAuth auth;

    /**
     * Embedded HTTP server instance.
     */
    protected HttpServer server;

    /**
     * Checks applied to every request before its handler.
     */
    protected RequestGuard guard = new RequestGuard(EndpointConfig.DEFAULT_MAX_REQUEST_BYTES, new RequestHosts(List.of()));

    /**
     * Starts the HTTP endpoint with the given configuration.
     *
     * @param config EndpointConfig containing port and authentication settings.
     * @throws IOException If an I/O error occurs during server startup.
     */
    public abstract void start(EndpointConfig config) throws IOException;

    /**
     * Sets up authentication and request checks from an endpoint configuration.
     *
     * @param config Endpoint configuration.
     * @param name   Endpoint name, used as the authentication realm and in logs.
     * @throws IOException If authentication is asked for without an authValue, so the endpoint must not start.
     */
    protected void configure(EndpointConfig config, String name) throws IOException {
        if (config.isAuthValueMissing()) {
            log.error("{} not started: authType is {} but authValue is blank", name, config.getAuthType());
            throw new IOException(name + " authType is " + config.getAuthType() + " but authValue is blank");
        }
        this.auth = new HttpAuth(config, name);
        this.guard = new RequestGuard(config.getMaxRequestBytes(), new RequestHosts(config.getAllowedHosts()));
        String warning = openWarning(config, name);
        if (warning != null) {
            log.warn(warning);
        }
    }

    /**
     * Describes an endpoint that serves everyone who can reach it.
     * <p>Without authentication the allowList restricts nothing: it only lets listed addresses skip authentication.
     *
     * @param config Endpoint configuration.
     * @param name   Endpoint name.
     * @return Warning, or null when the endpoint requires authentication.
     */
    static String openWarning(EndpointConfig config, String name) {
        if (config.isAuthEnabled()) {
            return null;
        }
        return name + " has no authentication: anyone who can reach it can use it"
                + (config.getAllowList().isEmpty() ? "" : " (allowList does not restrict access without authentication)")
                + "; set authType and authValue, or bind it to a trusted network";
    }

    /**
     * Creates the HTTP server with the default worker pool.
     *
     * @param port Port to listen on.
     * @return HttpServer instance.
     * @throws IOException If the port cannot be bound.
     */
    protected static HttpServer createServer(int port) throws IOException {
        return createServer(port, EndpointConfig.DEFAULT_THREADS, EndpointConfig.DEFAULT_QUEUE);
    }

    /**
     * Creates the HTTP server.
     * <p>Requests run on a bounded pool of workers, so a slow client holds one worker rather than the
     * thread that accepts connections. When every worker is busy and the queue is full, the connection
     * is closed.
     * <p>Each request runs with a clean log context.
     *
     * @param port    Port to listen on.
     * @param threads Workers serving requests.
     * @param queue   Requests that may wait for a worker.
     * @return HttpServer instance.
     * @throws IOException If the port cannot be bound.
     */
    protected static HttpServer createServer(int port, int threads, int queue) throws IOException {
        HttpServer httpServer = HttpServer.create(new InetSocketAddress(port), 10);
        AtomicInteger number = new AtomicInteger();
        ThreadPoolExecutor workers = new ThreadPoolExecutor(threads, threads, 60, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(queue),
                task -> {
                    Thread thread = new Thread(task, "http-" + port + "-" + number.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                },
                (task, executor) -> {
                    if (REJECTED_LOG.due(String.valueOf(port))) {
                        log.warn("HTTP port {} is busy: {} workers and {} queued requests; closing new connections",
                                port, threads, queue);
                    }
                    throw new RejectedExecutionException("HTTP workers busy");
                });
        workers.allowCoreThreadTimeOut(true);
        httpServer.setExecutor(new CleanLogContextExecutor(workers));
        return httpServer;
    }

    /**
     * Registers a handler for a path, behind the {@link RequestGuard}.
     *
     * @param path    Path the handler serves, and those under it.
     * @param handler Request handler.
     */
    protected void createContext(String path, HttpHandler handler) {
        server.createContext(path, handler).getFilters().add(guard);
    }

    /**
     * Stops the HTTP endpoint if it is running, and its workers.
     */
    public void stop() {
        if (server != null) {
            server.stop(0);
            if (server.getExecutor() instanceof CleanLogContextExecutor executor) {
                executor.workers.shutdownNow();
            }
            server = null;
        }
    }

    /**
     * Sets a system property unless it is already set.
     *
     * @param name  Property name.
     * @param value Default value.
     */
    private static void setDefaultProperty(String name, String value) {
        if (System.getProperty(name) == null) {
            System.setProperty(name, value);
        }
    }

    /**
     * Runs each request on the workers with a clean log context.
     *
     * @param workers Worker pool.
     */
    private record CleanLogContextExecutor(ExecutorService workers) implements Executor {
        @Override
        public void execute(Runnable task) {
            workers.execute(() -> {
                Session.clearLogContext();
                try {
                    task.run();
                } finally {
                    Session.clearLogContext();
                }
            });
        }
    }

    /**
     * Handles requests for the favicon.ico file.
     *
     * @param exchange The HTTP exchange object.
     * @throws IOException If an I/O error occurs.
     */
    protected void handleFavicon(HttpExchange exchange) throws IOException {
        log.trace("Handling /favicon.ico: method={}, uri={}, remote={}",
                exchange.getRequestMethod(), exchange.getRequestURI(), exchange.getRemoteAddress());
        try (InputStream is = getClass().getClassLoader().getResourceAsStream("favicon.ico")) {
            if (is == null) {
                sendText(exchange, 404, "Not Found");
                return;
            }
            byte[] faviconBytes = is.readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "image/x-icon");
            exchange.getResponseHeaders().set("Cache-Control", "public, max-age=86400");
            exchange.sendResponseHeaders(200, faviconBytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(faviconBytes);
            }
            log.trace("Sent favicon: bytes={}", faviconBytes.length);
        } catch (IOException e) {
            log.error("Could not read favicon.ico", e);
            sendText(exchange, 500, "Internal Server Error");
        }
    }

    /**
     * Sends a JSON response with the specified HTTP status code.
     *
     * @param exchange HTTP exchange.
     * @param code     HTTP status code.
     * @param json     JSON payload.
     * @throws IOException If an I/O error occurs.
     */
    void sendJson(HttpExchange exchange, int code, String json) throws IOException {
        sendJsonLater(exchange, code, json, 0);
    }

    /**
     * Most answers waiting to be sent late; beyond them answers are sent at once.
     */
    static final int MAX_DELAYED = 10_000;

    private static final AtomicInteger DELAYED = new AtomicInteger();

    private static final ScheduledExecutorService DELAYER = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "http-delayed-answers");
        thread.setDaemon(true);
        return thread;
    });

    /**
     * Sends a JSON response after a delay, without holding a worker meanwhile.
     * <p>The worker returns at once and the answer is sent from a timer, so slowing a client down does not let it
     * take every worker. When {@link #MAX_DELAYED} answers already wait, the answer is sent at once.
     *
     * @param exchange    The HTTP exchange object.
     * @param code        The HTTP status code.
     * @param json        The JSON string to send.
     * @param delayMillis Delay in milliseconds; 0 sends at once.
     * @throws IOException If an I/O error occurs when sending at once.
     */
    void sendJsonLater(HttpExchange exchange, int code, String json, long delayMillis) throws IOException {
        if (delayMillis > 0 && DELAYED.incrementAndGet() <= MAX_DELAYED) {
            DELAYER.schedule(() -> {
                try {
                    writeJson(exchange, code, json);
                } catch (IOException e) {
                    log.debug("Delayed answer not sent: {}", e.getMessage());
                    exchange.close();
                } finally {
                    DELAYED.decrementAndGet();
                }
            }, delayMillis, TimeUnit.MILLISECONDS);
            return;
        }
        if (delayMillis > 0) {
            DELAYED.decrementAndGet();
        }
        writeJson(exchange, code, json);
    }

    private void writeJson(HttpExchange exchange, int code, String json) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
        log.debug("Sent JSON response: status={}, bytes={}", code, bytes.length);
    }

    /**
     * Sends an HTML response with the specified HTTP status code.
     *
     * @param exchange HTTP exchange.
     * @param code     HTTP status code.
     * @param html     HTML payload.
     * @throws IOException If an I/O error occurs.
     */
    void sendHtml(HttpExchange exchange, int code, String html) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
        log.trace("Sent HTML response: status={}, bytes={}", code, bytes.length);
    }

    /**
     * Sends a plain text response with the specified HTTP status code.
     *
     * @param exchange HTTP exchange.
     * @param code     HTTP status code.
     * @param text     Plain text payload.
     * @throws IOException If an I/O error occurs.
     */
    void sendText(HttpExchange exchange, int code, String text) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
        log.debug("Sent text response: status={}, bytes={}", code, bytes.length);
    }

    /**
     * Sends a response with the specified HTTP status code, content type, and payload.
     *
     * @param exchange    HTTP exchange.
     * @param code        HTTP status code.
     * @param contentType Content-Type header value.
     * @param response    Response payload.
     * @throws IOException If an I/O error occurs.
     */
    protected void sendResponse(HttpExchange exchange, int code, String contentType, String response) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
        log.trace("Sent response: status={}, contentType={}, bytes={}", code, contentType, bytes.length);
    }

    /**
     * Sends an error HTTP response.
     *
     * @param exchange HTTP exchange.
     * @param code     HTTP error code.
     * @param message  Error message.
     * @throws IOException If an I/O error occurs.
     */
    protected void sendError(HttpExchange exchange, int code, String message) throws IOException {
        byte[] bytes = message.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
        log.debug("Sent error response: status={}, bytes={}", code, bytes.length);
    }

    /**
     * Answers a request that failed with a generic 500 and logs why.
     * <p>The detail stays in the log: exception messages can carry paths, queries or driver
     * messages that are not for the client. A body that grew past the size limit is answered with 413.
     *
     * @param exchange HTTP exchange.
     * @param request  What was being served, such as the path.
     * @param e        Failure.
     * @throws IOException If an I/O error occurs.
     */
    void sendInternalError(HttpExchange exchange, String request, Exception e) throws IOException {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof RequestGuard.BodyTooLargeException) {
                log.warn("Refusing {} from {}: {}", request, exchange.getRemoteAddress(), cause.getMessage());
                RequestGuard.sendTooLarge(exchange);
                return;
            }
        }
        log.error("Error processing {}: {}", request, e.getMessage(), e);
        sendText(exchange, 500, "Internal Server Error");
    }

    /**
     * Reads a resource file from the classpath into a string.
     *
     * @param path The path to the resource file.
     * @return The content of the file as a string.
     * @throws IOException If the resource is not found or cannot be read.
     */
    String readResourceFile(String path) throws IOException {
        try (InputStream is = getClass().getClassLoader().getResourceAsStream(path)) {
            if (is == null) {
                throw new IOException("Resource not found: " + path);
            }
            try (InputStreamReader isr = new InputStreamReader(is, StandardCharsets.UTF_8);
                 BufferedReader reader = new BufferedReader(isr)) {
                return reader.lines().collect(Collectors.joining("\n"));
            }
        }
    }
}
