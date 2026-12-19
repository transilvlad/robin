package com.mimecast.robin.endpoints;

import com.mimecast.robin.config.server.EndpointConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.HealthStatus;
import com.sun.net.httpserver.HttpExchange;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * API endpoint for case submission and queue management.
 *
 * <p>Starts a lightweight HTTP server to accept JSON/JSON5 case definitions
 * (either as raw JSON in the body or by providing a file path) and executes the client.
 *
 * <p>Endpoints are handled by dedicated handler classes:
 * <ul>
 *   <li><b>GET /</b> — Landing page ({@link ApiEndpoint})</li>
 *   <li><b>POST /client/send</b> — Send messages ({@link ClientSendHandler})</li>
 *   <li><b>POST /client/queue</b> — Queue messages ({@link ClientQueueHandler})</li>
 *   <li><b>GET /client/queue/info</b> — Queue node information ({@link QueueOperationsHandler})</li>
 *   <li><b>GET /client/queue/list</b> — List queue ({@link QueueOperationsHandler})</li>
 *   <li><b>POST /client/queue/delete|retry|bounce|adopt</b> — Queue operations ({@link QueueOperationsHandler})</li>
 *   <li><b>GET /logs</b> — Search logs ({@link LogsHandler})</li>
 *   <li><b>GET|POST|PATCH|DELETE /users/...</b> — User management ({@link UsersHandler})</li>
 *   <li><b>GET|POST|PATCH|DELETE /store/...</b> — Storage browser ({@link StoreHandler})</li>
 *   <li><b>GET|POST|PATCH|DELETE /store-rocksdb/...</b> — RocksDB mailbox API ({@link StoreRocksDbHandler})</li>
 *   <li><b>GET /health</b> — Health check ({@link ApiEndpoint})</li>
 * </ul>
 */
public class ApiEndpoint extends HttpEndpoint {
    private static final Logger log = LogManager.getLogger(ApiEndpoint.class);

    /**
     * Shortest /logs query: shorter ones match most lines.
     */
    static final int MIN_LOGS_QUERY = 3;

    /**
     * Room for headers, JSON and multipart framing on top of an encoded message.
     */
    static final long REQUEST_FRAMING_BYTES = 1048576L;

    /**
     * Gets the largest request body accepted: by default enough for a message at the largest SMTP
     * {@code messageSizeLimit}, base64 encoded in JSON, and no less than the endpoint default.
     * <p>A configured {@code maxRequestBytes} is kept, with a warning when such a message would not fit.
     *
     * @param config Endpoint configuration.
     * @return Bytes.
     */
    @Override
    protected long maxRequestBytes(EndpointConfig config) {
        long largestMessage = 0;
        if (Config.getServer() != null) {
            largestMessage = Math.max(Config.getServer().getSmtpConfig().getEmailSizeLimit(),
                    Math.max(Config.getServer().getSecureConfig().getEmailSizeLimit(),
                            Config.getServer().getSubmissionConfig().getEmailSizeLimit()));
        }
        return maxRequestBytes(config, largestMessage);
    }

    /**
     * Gets the largest request body accepted for a message size limit.
     *
     * @param config         Endpoint configuration.
     * @param largestMessage Largest message accepted over SMTP, in bytes, or 0 when unlimited.
     * @return Bytes.
     */
    static long maxRequestBytes(EndpointConfig config, long largestMessage) {
        long configured = config.getMaxRequestBytes();
        if (largestMessage <= 0) {
            return configured;
        }
        long needed = Math.min(1073741824L, (largestMessage + 2) / 3 * 4 + REQUEST_FRAMING_BYTES);
        if (config.hasProperty("maxRequestBytes")) {
            if (configured < needed) {
                log.warn("API maxRequestBytes {} is below the {} bytes a message at the SMTP messageSizeLimit of {} "
                        + "needs base64 encoded in JSON; larger messages are refused with 413",
                        configured, needed, largestMessage);
            }
            return configured;
        }
        return Math.max(configured, needed);
    }

    /**
     * Starts the API endpoint with endpoint configuration.
     *
     * @param config EndpointConfig containing port and authentication settings (authType, authValue, allowList).
     * @throws IOException If an I/O error occurs during server startup.
     */
    @Override
    public void start(EndpointConfig config) throws IOException {
        // Initialize authentication handler.
        configure(config, "API");

        // Get storage path override from config.
        String configuredStoragePath = config.getStringProperty("storagePath");
        String storagePathOverride = (configuredStoragePath == null || configuredStoragePath.isBlank())
                ? null : configuredStoragePath;

        // Directory JSON cases may read local files from; none when not configured.
        String configuredCaseFiles = config.getStringProperty("caseFilesPath");
        Path caseFilesPath = configuredCaseFiles == null || configuredCaseFiles.isBlank()
                ? null : Paths.get(configuredCaseFiles);

        // Create handlers.
        ClientSendHandler clientSendHandler = new ClientSendHandler(this, auth, caseFilesPath);
        ClientQueueHandler clientQueueHandler = new ClientQueueHandler(this, auth, caseFilesPath);
        QueueOperationsHandler queueHandler = new QueueOperationsHandler(this, auth);
        LoginThrottle loginThrottle = new LoginThrottle(LoginThrottle.Settings.from(config));
        UsersHandler usersHandler = new UsersHandler(this, auth, loginThrottle);
        MailProxyAuthHandler mailProxyAuthHandler = new MailProxyAuthHandler(this, auth, loginThrottle);
        StoreHandler storeHandler = new StoreHandler(this, auth, storagePathOverride);
        StoreRocksDbHandler storeRocksDbHandler = new StoreRocksDbHandler(this, auth);

        // Bind the HTTP server to the configured API port.
        int apiPort = config.getPort(8090);
        this.server = createServer(apiPort, config.getThreads(), config.getQueue());

        // Register endpoints.

        // Landing page for API endpoint discovery.
        createContext("/", this::handleLandingPage);

        // Favicon.
        createContext("/favicon.ico", this::handleFavicon);

        // Client send endpoint.
        createContext("/client/send", clientSendHandler::handle);

        // Client queue submission endpoint.
        createContext("/client/queue", clientQueueHandler::handle);

        // Queue node information endpoint.
        createContext("/client/queue/info", queueHandler::handleInfo);

        // Queue listing endpoint.
        createContext("/client/queue/list", queueHandler::handleList);

        // Queue control endpoints.
        createContext("/client/queue/delete", queueHandler::handleDelete);
        createContext("/client/queue/retry", queueHandler::handleRetry);
        createContext("/client/queue/bounce", queueHandler::handleBounce);
        createContext("/client/queue/adopt", queueHandler::handleAdopt);

        // Logs search endpoint.
        createContext("/logs", this::handleLogs);

        // User integration endpoints.
        createContext("/users", usersHandler::handle);
        createPriorityContext("/users/authenticate", usersHandler::handle);

        // Mail proxy authentication endpoint (nginx auth_http).
        createPriorityContext("/mail/proxy-auth", mailProxyAuthHandler::handle);

        // Storage browser endpoint.
        createContext("/store", storeHandler::handle);

        // RocksDB mailbox endpoint.
        createContext("/store-rocksdb", storeRocksDbHandler::handle);

        // Health endpoint, shared with the service endpoint.
        createPriorityContext("/health", exchange -> {
            HealthStatus.State state = HealthStatus.current();
            sendJson(exchange, HealthStatus.httpCode(state), HealthStatus.json(state));
        });

        // Start the embedded server on a background thread.
        new Thread(this.server::start).start();
        log.info("Landing available at http://localhost:{}/", apiPort);
        log.info("Send endpoint available at http://localhost:{}/client/send", apiPort);
        log.info("Queue endpoint available at http://localhost:{}/client/queue", apiPort);
        log.info("Queue info available at http://localhost:{}/client/queue/info", apiPort);
        log.info("Queue list available at http://localhost:{}/client/queue/list", apiPort);
        log.info("Queue delete available at http://localhost:{}/client/queue/delete", apiPort);
        log.info("Queue retry available at http://localhost:{}/client/queue/retry", apiPort);
        log.info("Queue bounce available at http://localhost:{}/client/queue/bounce", apiPort);
        log.info("Queue adopt available at http://localhost:{}/client/queue/adopt", apiPort);
        log.info("Logs available at http://localhost:{}/logs", apiPort);
        log.info("Users available at http://localhost:{}/users", apiPort);
        if (Config.getServer().getDovecot().getProxyAuth().isEnabled()) {
            log.info("Mail proxy auth available at http://localhost:{}/mail/proxy-auth", apiPort);
        }
        log.info("Store available at http://localhost:{}/store/", apiPort);
        log.info("RocksDB store available at http://localhost:{}/store-rocksdb/", apiPort);
        log.info("Health available at http://localhost:{}/health", apiPort);
        if (auth.isAuthEnabled()) {
            log.info("Authentication is enabled");
        }
    }

    /**
     * Serves a simple HTML landing page that documents available API endpoints.
     *
     * @param exchange HTTP exchange containing request and response.
     * @throws IOException If an I/O error occurs while serving the page.
     */
    private void handleLandingPage(HttpExchange exchange) throws IOException {
        log.debug("Handling landing page request: method={}, uri={}, remote={}",
                exchange.getRequestMethod(), exchange.getRequestURI(), exchange.getRemoteAddress());

        if (!auth.isAuthenticated(exchange)) {
            auth.sendAuthRequired(exchange);
            return;
        }

        try {
            String response = readResourceFile("api-endpoints-ui.html");
            sendHtml(exchange, 200, response);
            log.debug("Landing page served successfully");
        } catch (IOException e) {
            log.error("Could not read api-endpoints-ui.html", e);
            sendText(exchange, 500, "Internal Server Error");
        }
    }

    /**
     * Handles <b>GET /logs</b> requests.
     *
     * <p>Searches current and previous log4j2 log files for lines matching a query string of at least
     * {@link #MIN_LOGS_QUERY} characters; results are capped, see {@link LogsHandler}.
     *
     * @param exchange HTTP exchange containing request and response.
     * @throws IOException If an I/O error occurs while processing the request.
     */
    private void handleLogs(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            log.debug("Rejecting non-GET request to /logs: method={}", exchange.getRequestMethod());
            sendText(exchange, 405, "Method Not Allowed");
            return;
        }

        if (!auth.isAuthenticated(exchange)) {
            auth.sendAuthRequired(exchange);
            return;
        }

        log.debug("GET /logs from {}", exchange.getRemoteAddress());
        try {
            var queryParams = ApiEndpointUtils.parseQuery(exchange.getRequestURI());
            String query = queryParams.get("query");
            if (query == null || query.isBlank()) {
                query = queryParams.get("q");
            }

            if (query == null || query.isBlank()) {
                String usage = "Usage: /logs?query=<search-term>\n" +
                        "       /logs?q=<search-term>\n\n" +
                        "Searches the current and previous log4j2 log files for lines matching the query string.\n" +
                        "Returns matching lines as plain text.\n";
                sendText(exchange, 200, usage);
                return;
            }

            if (query.length() < MIN_LOGS_QUERY) {
                sendText(exchange, 400, "Query must be at least " + MIN_LOGS_QUERY + " characters");
                return;
            }

            LogsHandler logsHandler = new LogsHandler();
            String results = logsHandler.searchLogs(query);
            sendText(exchange, 200, results);
        } catch (Exception e) {
            sendInternalError(exchange, "/logs", e);
        }
    }
}
