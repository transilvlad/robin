package com.mimecast.robin.endpoints;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mimecast.robin.bots.BotRetrySpool;
import com.mimecast.robin.config.store.ConfigStoreSyncManager;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.HealthStatus;
import com.mimecast.robin.main.Server;
import com.mimecast.robin.metrics.MetricsCron;
import com.mimecast.robin.queue.RelayDequeue;
import com.mimecast.robin.storage.LmtpConnectionPool;
import com.mimecast.robin.storage.PooledLmtpDelivery;
import com.mimecast.robin.queue.RelayQueueService;
import com.mimecast.robin.queue.RetryScheduler;
import com.mimecast.robin.smtp.SmtpListener;
import com.sun.net.httpserver.HttpExchange;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Extended service endpoint for Robin-specific statistics.
 *
 * <p>This class extends {@link ServiceEndpoint} to add Robin-specific metrics including:
 * <p>- SMTP listener thread pool statistics
 * <p>- Relay queue size and retry histogram
 * <p>- Retry scheduler configuration and cron execution stats
 * <p>- Metrics cron execution stats
 * <p>- Configuration reload via HTTP API endpoint
 */
public class RobinServiceEndpoint extends ServiceEndpoint {
    private static final Logger log = LogManager.getLogger(RobinServiceEndpoint.class);

    private static final Object CONFIG_RELOAD_LOCK = new Object();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    /**
     * Overrides createContexts to add config endpoints at the top in landing page order.
     * Organizes endpoints into logical groups: config, metrics, and system.
     */
    @Override
    protected void createContexts() {
        int port = server.getAddress().getPort();

        // Landing page.
        createContext("/", this::handleLandingPage);
        log.info("Landing available at http://localhost:{}/", port);

        // Favicon.
        createContext("/favicon.ico", this::handleFavicon);

        // Config endpoints at the top (matching landing page order).
        createContext("/config", this::handleConfigViewer);
        log.info("Config viewer available at http://localhost:{}/config", port);

        createContext("/config/reload", this::handleConfigReload);
        log.info("Config reload available at http://localhost:{}/config/reload", port);
        createContext("/config/status", this::handleConfigStatus);

        createContext("/config/sync/status", this::handleConfigSyncStatus);
        log.info("Config sync status available at http://localhost:{}/config/sync/status", port);

        // System endpoints grouped under /system
        createContext("/system/env", this::handleEnv);
        log.info("Environment variables available at http://localhost:{}/system/env", port);

        createContext("/system/props", this::handleSysProps);
        log.info("System properties available at http://localhost:{}/system/props", port);

        createContext("/system/threads", this::handleThreads);
        log.info("Thread dump available at http://localhost:{}/system/threads", port);

        createContext("/system/heapdump", this::handleHeapDump);
        log.info("Heap dump available at http://localhost:{}/system/heapdump", port);

        // Metrics endpoints grouped under /metrics
        createContext("/metrics", this::handleMetricsUi);
        log.info("Metrics UI available at http://localhost:{}/metrics", port);

        createContext("/metrics/graphite", this::handleGraphite);
        log.info("Graphite metrics available at http://localhost:{}/metrics/graphite", port);

        createContext("/metrics/prometheus", this::handlePrometheus);
        log.info("Prometheus metrics available at http://localhost:{}/metrics/prometheus", port);

        // Health endpoint last
        createPriorityContext("/health", this::handleHealth);
        log.info("Health available at http://localhost:{}/health", port);
    }

    /**
     * Generates JSON representation of SMTP listener statistics.
     *
     * @return JSON array string containing listener thread pool information.
     */
    private String getListenersJson() {
        List<SmtpListener> listeners = Server.getListeners();
        return listeners.stream()
                .map(listener -> String.format("{\"port\":%d,\"listening\":%b,\"threadPool\":{\"core\":%d,\"max\":%d,\"size\":%d,\"largest\":%d,\"active\":%d,\"queue\":%d,\"taskCount\":%d,\"completed\":%d,\"keepAliveSeconds\":%d}}",
                        listener.getPort(),
                        listener.isListening(),
                        listener.getCorePoolSize(),
                        listener.getMaximumPoolSize(),
                        listener.getPoolSize(),
                        listener.getLargestPoolSize(),
                        listener.getActiveThreads(),
                        listener.getQueueSize(),
                        listener.getTaskCount(),
                        listener.getCompletedTaskCount(),
                        listener.getKeepAliveSeconds()))
                .collect(Collectors.joining(",", "[", "]"));
    }

    /**
     * Generates JSON representation of relay queue statistics.
     */
    private String getQueueJson() {
        var stats = RelayQueueService.getQueueStats();
        return String.format(
                "{\"size\":%d,\"ready\":%d,\"claimed\":%d,\"dead\":%d,\"oldestReadyAtEpochSeconds\":%d,\"oldestClaimedAtEpochSeconds\":%d,\"reschedules\":%d}",
                stats.totalCount(),
                stats.readyCount(),
                stats.claimedCount(),
                stats.deadCount(),
                stats.oldestReadyAtEpochSeconds(),
                stats.oldestClaimedAtEpochSeconds(),
                RelayDequeue.getRescheduleCount()
        );
    }

    /**
     * Generates JSON representation of retry scheduler configuration and queue service statistics.
     *
     * @return JSON object string containing scheduler config and queue service execution info.
     */
    private String getSchedulerJson() {
        String schedulerConfigJson = String.format("{\"totalRetries\":%d,\"firstWaitMinutes\":%d,\"growthFactor\":%.2f}",
                RetryScheduler.getTotalRetries(),
                RetryScheduler.getFirstWaitMinutes(),
                RetryScheduler.getGrowthFactor());

        String serviceJson = String.format("{\"startDelaySeconds\":%d,\"housekeepingIntervalSeconds\":%d,\"workerThreads\":%d,\"maxInFlight\":%d,\"dispatchIdleMinMillis\":%d,\"dispatchIdleMaxMillis\":%d,\"currentDispatchIdleMillis\":%d,\"outcomeBatchSize\":%d,\"outcomeFlushMillis\":%d,\"currentOutcomeQueueDepth\":%d,\"currentInFlight\":%d,\"lastMutationBatchSize\":%d,\"lastMutationCommitDurationMillis\":%d,\"lastDispatchEpochSeconds\":%d,\"lastHousekeepingEpochSeconds\":%d,\"nextHousekeepingEpochSeconds\":%d}",
                RelayQueueService.getStartDelaySeconds(),
                RelayQueueService.getHousekeepingIntervalSeconds(),
                RelayQueueService.getWorkerThreads(),
                RelayQueueService.getMaxInFlight(),
                RelayQueueService.getDispatchIdleMinMillis(),
                RelayQueueService.getDispatchIdleMaxMillis(),
                RelayQueueService.getCurrentDispatchIdleMillis(),
                RelayQueueService.getOutcomeBatchSize(),
                RelayQueueService.getOutcomeFlushMillis(),
                RelayQueueService.getCurrentOutcomeQueueDepth(),
                RelayQueueService.getCurrentInFlight(),
                RelayQueueService.getLastMutationBatchSize(),
                RelayQueueService.getLastMutationCommitDurationMillis(),
                RelayQueueService.getLastDispatchEpochSeconds(),
                RelayQueueService.getLastHousekeepingEpochSeconds(),
                RelayQueueService.getNextHousekeepingEpochSeconds());

        return String.format("{\"config\":%s,\"service\":%s}", schedulerConfigJson, serviceJson);
    }

    /**
     * Generates JSON representation of metrics cron execution statistics.
     *
     * @return JSON object string containing metrics cron execution info.
     */
    private String getMetricsCronJson() {
        return String.format("{\"intervalSeconds\":%d,\"lastExecutionEpochSeconds\":%d,\"nextExecutionEpochSeconds\":%d}",
                MetricsCron.getIntervalSeconds(),
                MetricsCron.getLastExecutionEpochSeconds(),
                MetricsCron.getNextExecutionEpochSeconds());
    }

    /**
     * Generates JSON representation of bot processing thread pool statistics.
     *
     * @return JSON object string containing bot pool information.
     */
    private String getBotPoolJson() {
        java.util.concurrent.ExecutorService botExecutor = Server.getBotExecutor();
        if (botExecutor == null) {
            return "{\"enabled\":false}";
        }

        // A fixed number of threads, with the bot messages running and waiting bounded by threads and queueSize.
        if (botExecutor instanceof java.util.concurrent.ThreadPoolExecutor) {
            java.util.concurrent.ThreadPoolExecutor tpe = (java.util.concurrent.ThreadPoolExecutor) botExecutor;
            return String.format("{\"enabled\":true,\"type\":\"fixedThreadPool\",\"maxThreads\":%d,\"poolSize\":%d,\"activeThreads\":%d,\"queueSize\":%d,\"queueCapacity\":%d,\"taskCount\":%d,\"completedTaskCount\":%d,\"rejected\":%d}",
                    tpe.getMaximumPoolSize(),
                    tpe.getPoolSize(),
                    tpe.getActiveCount(),
                    tpe.getQueue().size(),
                    Config.getServer().getBots().getQueueSize(),
                    tpe.getTaskCount(),
                    tpe.getCompletedTaskCount(),
                    Server.getBotRejections());
        }

        return "{\"enabled\":true,\"type\":\"unknown\"}";
    }

    /**
     * Generates JSON representation of the LMTP connection pool.
     *
     * @return JSON object string containing LMTP pool information.
     */
    private String getLmtpPoolJson() {
        LmtpConnectionPool lmtpPool = Server.getLmtpPool();
        if (lmtpPool == null) {
            return "{\"enabled\":false}";
        }

        return String.format("{\"enabled\":true,\"maxSize\":%d,\"total\":%d,\"idle\":%d,\"borrowed\":%d,\"borrowTimeouts\":%d,\"invalidations\":%d,\"resetFailures\":%d,\"transactionFailures\":%d,\"connectionFailures\":%d,\"deliverySuccesses\":%d,\"maxMessagesPerConnection\":%d,\"retiredByMessageLimit\":%d}",
                lmtpPool.getPoolSize(),
                lmtpPool.getTotalConnections(),
                lmtpPool.getIdleCount(),
                lmtpPool.getBorrowedCount(),
                lmtpPool.getBorrowTimeoutCount(),
                lmtpPool.getInvalidationCount(),
                lmtpPool.getResetFailureCount(),
                PooledLmtpDelivery.getTransactionFailureCount(),
                PooledLmtpDelivery.getConnectionFailureCount(),
                PooledLmtpDelivery.getSuccessCount(),
                lmtpPool.getMaxMessagesPerConnection(),
                lmtpPool.getMessageLimitRetirementCount());
    }

    /**
     * Handles GET requests to display configuration viewer UI.
     * Shows properties and server configuration in formatted JSON with reload button; secrets are hidden.
     *
     * @param exchange The HTTP exchange object.
     * @throws IOException If an I/O error occurs.
     */
    private void handleConfigViewer(HttpExchange exchange) throws IOException {
        log.debug("Handling /config: method={}, uri={}, remote={}",
                exchange.getRequestMethod(), exchange.getRequestURI(), exchange.getRemoteAddress());

        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, "text/plain; charset=utf-8", "Method Not Allowed");
            return;
        }

        if (!auth.isAuthenticated(exchange)) {
            auth.sendAuthRequired(exchange);
            return;
        }

        try {
            String propertiesJson = GSON.toJson(SecretRedactor.redact(Config.getProperties().getMap()));
            String serverJson = GSON.toJson(SecretRedactor.redact(Config.getServer().getMap()));
            String html = buildConfigViewerHtml(propertiesJson, serverJson);

            sendResponse(exchange, 200, "text/html; charset=utf-8", html);
            log.debug("Config viewer page served successfully");
        } catch (IOException e) {
            log.error("Failed to read config viewer template: {}", e.getMessage());
            sendResponse(exchange, 500, "text/plain; charset=utf-8", "Internal Server Error");
        } catch (Exception e) {
            log.error("Failed to generate config viewer: {}", e.getMessage());
            sendResponse(exchange, 500, "text/plain; charset=utf-8", "Internal Server Error");
        }
    }

    /**
     * Handles POST requests to reload server configuration.
     * Thread-safe using synchronized block to serialize reload operations.
     * Configuration changes apply immediately without server restart.
     *
     * @param exchange The HTTP exchange object.
     * @throws IOException If an I/O error occurs.
     */
    private void handleConfigReload(HttpExchange exchange) throws IOException {
        log.debug("Handling /config/reload: method={}, uri={}, remote={}",
                exchange.getRequestMethod(), exchange.getRequestURI(), exchange.getRemoteAddress());

        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, "text/plain; charset=utf-8", "Method Not Allowed");
            return;
        }

        if (!auth.isAuthenticated(exchange)) {
            auth.sendAuthRequired(exchange);
            return;
        }

        try {
            Map<String, Object> result;
            synchronized (CONFIG_RELOAD_LOCK) {
                log.info("Configuration reload triggered via API");
                result = Config.triggerReload();
                log.info("Configuration snapshot reloaded; existing services require restart");
            }

            String response = GSON.toJson(result);
            sendResponse(exchange, 200, "application/json; charset=utf-8", response);
        } catch (Exception e) {
            // The reply stays general; the log names the file or setting that was refused.
            log.error("Failed to reload configuration: {}{}", e.getMessage(),
                    e.getCause() != null ? ": " + e.getCause().getMessage() : "");
            String errorResponse = GSON.toJson(Map.of("status", "error", "applied", false,
                    "message", "Configuration reload failed; prior snapshot retained"));
            sendResponse(exchange, 500, "application/json; charset=utf-8", errorResponse);
        }
    }

    private void handleConfigStatus(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, "text/plain; charset=utf-8", "Method Not Allowed");
            return;
        }
        if (!auth.isAuthenticated(exchange)) {
            auth.sendAuthRequired(exchange);
            return;
        }
        sendResponse(exchange, 200, "application/json; charset=utf-8", GSON.toJson(Config.getReloadStatus()));
    }

    private void handleConfigSyncStatus(HttpExchange exchange) throws IOException {
        log.debug("Handling /config/sync/status: method={}, uri={}, remote={}",
                exchange.getRequestMethod(), exchange.getRequestURI(), exchange.getRemoteAddress());

        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, "text/plain; charset=utf-8", "Method Not Allowed");
            return;
        }

        if (!auth.isAuthenticated(exchange)) {
            auth.sendAuthRequired(exchange);
            return;
        }

        String body = GSON.toJson(ConfigStoreSyncManager.getStatus().toMap());
        sendResponse(exchange, 200, "application/json; charset=utf-8", body);
    }

    /**
     * Handles requests for the application's health status with Robin-specific stats.
     * <p>Provides a JSON response with status, uptime, listeners, queue, scheduler, and metrics cron information.
     * <p>The status and HTTP code match the public response; if the stats cannot be gathered, the status is still
     * returned with a {@code detailError}.
     *
     * @param exchange The HTTP exchange object.
     * @throws IOException If an I/O error occurs.
     */
    @Override
    protected void handleHealth(HttpExchange exchange) throws IOException {
        if (!auth.isAuthenticated(exchange)) {
            super.handleHealth(exchange);
            return;
        }
        log.debug("Handling /health: method={}, uri={}, remote={}",
                exchange.getRequestMethod(), exchange.getRequestURI(), exchange.getRemoteAddress());

        HealthStatus.State state = HealthStatus.current();
        String response;
        try {
            response = String.format("{\"status\":\"%s\",\"uptime\":\"%s\",\"listeners\":%s,\"queue\":%s,\"scheduler\":%s,\"metricsCron\":%s,\"botPool\":%s,\"botRetry\":%s,\"lmtpPool\":%s}",
                    state,
                    HealthStatus.uptime(),
                    getListenersJson(), // Listener stats.
                    getQueueJson(), // Queue stats and retry histogram.
                    getSchedulerJson(), // Scheduler config and cron stats.
                    getMetricsCronJson(), // Metrics cron stats.
                    getBotPoolJson(), // Bot processing thread pool stats.
                    BotRetrySpool.getStatsJson(), // Report bot endpoint retry stats.
                    getLmtpPoolJson() // LMTP connection pool stats.
            );
        } catch (RuntimeException e) {
            log.warn("Unable to gather health details: {}", e.getMessage());
            response = String.format("{\"status\":\"%s\",\"uptime\":\"%s\",\"detailError\":\"%s\"}",
                    state, HealthStatus.uptime(), e.getClass().getSimpleName());
        }
        sendResponse(exchange, HealthStatus.httpCode(state), "application/json; charset=utf-8", response);
    }

    /**
     * Builds the HTML page for configuration viewer by loading from resource file and replacing placeholders.
     * Adds lazy-loaded external server configuration maps at the bottom.
     *
     * @param propertiesJson Properties configuration as JSON string.
     * @param serverJson     Server configuration as JSON string.
     * @return Complete HTML page.
     * @throws IOException If the resource file cannot be read.
     */
    private String buildConfigViewerHtml(String propertiesJson, String serverJson) throws IOException {
        String html = readResourceFile("config-viewer-ui.html");
        html = html.replace("{{PROPERTIES_CONFIG}}", escapeHtml(propertiesJson))
                   .replace("{{SERVER_CONFIG}}", escapeHtml(serverJson));

        StringBuilder extra = new StringBuilder();
        appendConfigSection(extra, "Storage Configuration", Config.getServer().getStorage().getMap());
        appendConfigSection(extra, "Queue Configuration", Config.getServer().getQueue().getMap());
        appendConfigSection(extra, "Relay Configuration", Config.getServer().getRelay().getMap());
        appendConfigSection(extra, "Dovecot Configuration", Config.getServer().getDovecot().getMap());
        appendConfigSection(extra, "Prometheus Configuration", Config.getServer().getPrometheus().getMap());
        appendConfigSection(extra, "Vault Configuration", Config.getServer().getVault().getMap());
        appendConfigSection(extra, "ClamAV Configuration", Config.getServer().getClamAV().getMap());
        appendConfigSection(extra, "Rspamd Configuration", Config.getServer().getRspamd().getMap());
        Map<String, ?> webhooks = Config.getServer().getWebhooks().entrySet().stream()
                .collect(Collectors.toMap(Map.Entry::getKey, e -> e.getValue().getMap()));
        appendConfigSection(extra, "Webhooks Configuration", webhooks);
        appendConfigSection(extra, "Users Configuration", Config.getServer().getUsers().getMap());
        Map<String, ?> scenarios = Config.getServer().getScenarios().entrySet().stream()
                .collect(Collectors.toMap(Map.Entry::getKey, e -> e.getValue().getMap()));
        appendConfigSection(extra, "Scenarios Configuration", scenarios);

        html = html.replace("{{EXTRA_CONFIGS}}", extra.toString());
        return html;
    }

    /**
     * Appends a configuration section HTML if the data is not empty.
     *
     * @param sb    Accumulator for sections.
     * @param title Section title.
     * @param data  Map or List data object.
     */
    private void appendConfigSection(StringBuilder sb, String title, Object data) {
        if (data instanceof Map && ((Map<?, ?>) data).isEmpty()) return;
        if (data instanceof List && ((List<?>) data).isEmpty()) return;
        String json = GSON.toJson(SecretRedactor.redact(data));
        sb.append("<div class=\"config-section\">")
          .append("<h2>").append(escapeHtml(title)).append("</h2>")
          .append("<pre>").append(escapeHtml(json)).append("</pre>")
          .append("</div>\n");
    }

    /**
     * Escapes HTML special characters to prevent XSS.
     *
     * @param text The text to escape.
     * @return The escaped text.
     */
    private String escapeHtml(String text) {
        if (text == null) return "";
        return text
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }
}
