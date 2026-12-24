package com.mimecast.robin.endpoints;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mimecast.robin.queue.PersistentQueue;
import com.mimecast.robin.queue.QueueAdoption;
import com.mimecast.robin.queue.QueueFiles;
import com.mimecast.robin.queue.QueueItem;
import com.mimecast.robin.queue.QueueItemState;
import com.mimecast.robin.queue.QueueListFilter;
import com.mimecast.robin.queue.QueuePage;
import com.mimecast.robin.queue.QueuePayloadException;
import com.mimecast.robin.queue.QueueStats;
import com.mimecast.robin.queue.RelayDequeue;
import com.mimecast.robin.queue.RelayQueueService;
import com.mimecast.robin.queue.RelaySession;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.SmtpResponses;
import com.mimecast.robin.smtp.session.Session;
import com.sun.net.httpserver.HttpExchange;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Handles queue-related HTTP operations for the API endpoint.
 *
 * <p>This class encapsulates all queue management functionality including:
 * <ul>
 *   <li>Queue node information (/client/queue/info)</li>
 *   <li>Queue listing with pagination (/client/queue/list)</li>
 *   <li>Queue item deletion (/client/queue/delete)</li>
 *   <li>Queue item retry (/client/queue/retry)</li>
 *   <li>Queue item bouncing (/client/queue/bounce)</li>
 *   <li>Adopting a retired node's queue rows (/client/queue/adopt)</li>
 * </ul>
 */
public class QueueOperationsHandler {
    private static final Logger log = LogManager.getLogger(QueueOperationsHandler.class);

    /**
     * The query parameters that filter a queue listing.
     */
    private static final List<String> LIST_FILTERS = List.of("state", "protocol", "retryMin", "retryMax", "node",
            "unowned", "search");
    private final Gson gson = new Gson();
    // Reports name every field, null or not.
    private final Gson reportGson = new GsonBuilder().serializeNulls().create();
    private final HttpEndpoint endpoint;
    private final HttpAuth auth;

    /**
     * Constructs a new QueueOperationsHandler.
     *
     * @param endpoint The parent HTTP endpoint for response utilities.
     * @param auth     The authentication handler.
     */
    public QueueOperationsHandler(HttpEndpoint endpoint, HttpAuth auth) {
        this.endpoint = endpoint;
        this.auth = auth;
    }

    /**
     * Checks if the request method matches expected and if the exchange is authenticated.
     *
     * @param exchange       HTTP exchange.
     * @param expectedMethod Expected HTTP method (e.g., "POST", "GET").
     * @return true if method and auth check pass, false otherwise.
     * @throws IOException If an I/O error occurs.
     */
    private boolean checkMethodAndAuth(HttpExchange exchange, String expectedMethod) throws IOException {
        if (!expectedMethod.equalsIgnoreCase(exchange.getRequestMethod())) {
            log.debug("Rejecting non-{} request: method={}", expectedMethod, exchange.getRequestMethod());
            endpoint.sendText(exchange, 405, "Method Not Allowed");
            return false;
        }

        if (!auth.isAuthenticated(exchange)) {
            auth.sendAuthRequired(exchange);
            return false;
        }

        return true;
    }

    /**
     * Handles <b>GET /client/queue/info</b> requests.
     *
     * <p>Describes the queue this node uses: its node ID, which is null when its rows are not
     * scoped to a node, the backend, the claim timeout and the item counts of the whole queue.
     */
    public void handleInfo(HttpExchange exchange) throws IOException {
        if (!checkMethodAndAuth(exchange, "GET")) {
            return;
        }

        log.debug("GET /client/queue/info from {}", exchange.getRemoteAddress());
        try {
            PersistentQueue<RelaySession> queue = PersistentQueue.getInstance();
            QueueStats stats = queue.stats();

            Map<String, Object> counts = new LinkedHashMap<>();
            counts.put("ready", stats.readyCount());
            counts.put("claimed", stats.claimedCount());
            counts.put("dead", stats.deadCount());
            counts.put("active", stats.totalCount());

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("nodeId", queue.getNodeId());
            response.put("queueId", queue.getQueueId());
            response.put("backend", queue.getBackendName());
            response.put("claimTimeoutSeconds", RelayQueueService.getClaimTimeoutSeconds());
            response.put("counts", counts);
            response.put("oldestReadyAtEpochSeconds", stats.oldestReadyAtEpochSeconds());
            response.put("oldestClaimedUntilEpochSeconds", stats.oldestClaimedAtEpochSeconds());

            endpoint.sendJson(exchange, 200, reportGson.toJson(response));
        } catch (Exception e) {
            endpoint.sendInternalError(exchange, "/client/queue/info", e);
        }
    }

    /**
     * Handles <b>POST /client/queue/delete</b> requests.
     *
     * <p>Deletes queue items by UID or UIDs, with the message files this node holds for them.
     * Items a worker is delivering are listed under "notReady" and left alone, as are, under
     * "unreadable", items the queue cannot delete without reading their payload, which it cannot.
     * <p>Accepts JSON body with either "uid" (single string) or "uids" (array of strings), see
     * {@link #readTargetUIDs}.
     */
    public void handleDelete(HttpExchange exchange) throws IOException {
        if (!checkMethodAndAuth(exchange, "POST")) {
            return;
        }

        log.info("POST /client/queue/delete from {}", exchange.getRemoteAddress());
        try {
            Set<String> targetUIDs = readTargetUIDs(exchange);
            if (targetUIDs == null) {
                return;
            }
            PersistentQueue<RelaySession> queue = PersistentQueue.getInstance();

            int deletedCount = 0;
            List<String> notReady = new ArrayList<>();
            List<String> unreadable = new ArrayList<>();
            long now = Instant.now().getEpochSecond();
            for (String uid : targetUIDs) {
                QueueItem<RelaySession> item;
                try {
                    item = queue.getByUID(uid);
                } catch (QueuePayloadException e) {
                    item = null; // Deleted all the same, without knowing its files.
                }
                try {
                    if (queue.deleteUnlessClaimed(uid, now)) {
                        deletedCount++;
                        if (item != null) {
                            // The files this node holds; rows other nodes own keep their files on those nodes.
                            QueueFiles.deletePersistedFiles(item.getPayload());
                        } else {
                            log.warn("Deleted queue item {} whose payload cannot be read, so its message files are not known; "
                                    + "the queue file sweep, when enabled, removes them", uid);
                        }
                    } else if (!queue.existingUIDs(List.of(uid)).isEmpty()) {
                        notReady.add(uid);
                    }
                } catch (QueuePayloadException e) {
                    unreadable.add(uid);
                }
            }
            log.info("Deleted {} queue items, notReady={}, unreadable={}", deletedCount, notReady, unreadable);

            Map<String, Object> response = new HashMap<>();
            response.put("status", "OK");
            response.put("deletedCount", deletedCount);
            response.put("notReady", notReady);
            response.put("unreadable", unreadable);
            response.put("queueSize", queue.size());

            String json = gson.toJson(response);
            endpoint.sendJson(exchange, 200, json);
        } catch (Exception e) {
            endpoint.sendInternalError(exchange, "/client/queue/delete", e);
        }
    }

    /**
     * Handles <b>POST /client/queue/retry</b> requests.
     *
     * <p>Retries queue items by UID or UIDs by making them immediately ready again. Dead items are
     * revived. Items a worker is delivering, and missing items, are listed under "notReady"; items
     * whose payload cannot be read under "unreadable".
     * <p>Accepts JSON body with either "uid" (single string) or "uids" (array of strings), see
     * {@link #readTargetUIDs}.
     */
    public void handleRetry(HttpExchange exchange) throws IOException {
        if (!checkMethodAndAuth(exchange, "POST")) {
            return;
        }

        log.info("POST /client/queue/retry from {}", exchange.getRemoteAddress());
        try {
            Set<String> targetUIDs = readTargetUIDs(exchange);
            if (targetUIDs == null) {
                return;
            }
            PersistentQueue<RelaySession> queue = PersistentQueue.getInstance();

            int retriedCount = 0;
            List<String> notReady = new ArrayList<>();
            List<String> unreadable = new ArrayList<>();
            for (String uid : targetUIDs) {
                try {
                    if (queue.retryNow(uid)) {
                        retriedCount++;
                    } else {
                        notReady.add(uid);
                    }
                } catch (QueuePayloadException e) {
                    unreadable.add(uid);
                }
            }

            log.info("Retried {} queue items, notReady={}, unreadable={}", retriedCount, notReady, unreadable);

            Map<String, Object> response = new HashMap<>();
            response.put("status", "OK");
            response.put("retriedCount", retriedCount);
            response.put("notReady", notReady);
            response.put("unreadable", unreadable);
            response.put("queueSize", queue.size());

            String json = gson.toJson(response);
            endpoint.sendJson(exchange, 200, json);
        } catch (Exception e) {
            endpoint.sendInternalError(exchange, "/client/queue/retry", e);
        }
    }

    /**
     * Handles <b>POST /client/queue/bounce</b> requests.
     *
     * <p>Bounces queue items by UID or UIDs: each sender gets a delivery status notification for
     * every remaining recipient and the item moves to the dead state. Items a worker is delivering,
     * dead or missing items are listed under "notReady" and left alone; items whose notification
     * could not be prepared are listed under "notNotified" and stay queued. Items another node
     * owns are listed under "otherNode" with that node's ID, to be bounced through that node.
     * Items whose payload cannot be read are listed under "unreadable".
     * <p>Accepts JSON body with either "uid" (single string) or "uids" (array of strings), see
     * {@link #readTargetUIDs}.
     */
    public void handleBounce(HttpExchange exchange) throws IOException {
        if (!checkMethodAndAuth(exchange, "POST")) {
            return;
        }

        log.info("POST /client/queue/bounce from {}", exchange.getRemoteAddress());
        try {
            Set<String> targetUIDs = readTargetUIDs(exchange);
            if (targetUIDs == null) {
                return;
            }
            PersistentQueue<RelaySession> queue = PersistentQueue.getInstance();

            RelayDequeue dequeue = new RelayDequeue(queue);
            int bouncedCount = 0;
            List<String> notReady = new ArrayList<>();
            List<String> notNotified = new ArrayList<>();
            Map<String, String> otherNode = new LinkedHashMap<>();
            List<String> unreadable = new ArrayList<>();
            for (String uid : targetUIDs) {
                try {
                    switch (dequeue.bounceByAdmin(uid, SmtpResponses.QUEUE_ADMIN_BOUNCE_554)) {
                        case BOUNCED -> bouncedCount++;
                        case NOT_READY -> notReady.add(uid);
                        case NOT_NOTIFIED -> notNotified.add(uid);
                        case OTHER_NODE -> {
                            QueueItem<RelaySession> item = queue.getByUID(uid);
                            if (item != null && item.getOwnerNode() != null) {
                                otherNode.put(uid, item.getOwnerNode());
                            } else {
                                notReady.add(uid);
                            }
                        }
                    }
                } catch (QueuePayloadException e) {
                    unreadable.add(uid);
                }
            }
            log.info("Bounced {} queue items, notReady={}, notNotified={}, otherNode={}, unreadable={}",
                    bouncedCount, notReady, notNotified, otherNode, unreadable);

            Map<String, Object> response = new HashMap<>();
            response.put("status", "OK");
            response.put("bouncedCount", bouncedCount);
            response.put("notReady", notReady);
            response.put("notNotified", notNotified);
            response.put("otherNode", otherNode);
            response.put("unreadable", unreadable);
            response.put("queueSize", queue.size());

            String json = gson.toJson(response);
            endpoint.sendJson(exchange, 200, json);
        } catch (Exception e) {
            endpoint.sendInternalError(exchange, "/client/queue/bounce", e);
        }
    }

    /**
     * Reads the queue items a request names, by its "uid" or "uids", each once and in the order
     * given; blank UIDs name none.
     *
     * @return The UIDs, or null once a 400 reply was sent for a request that names none.
     */
    private Set<String> readTargetUIDs(HttpExchange exchange) throws IOException {
        String body = ApiEndpointUtils.readBody(exchange.getRequestBody());
        if (body.isBlank()) {
            endpoint.sendText(exchange, 400, "Empty request body");
            return null;
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> payload = gson.fromJson(body, Map.class);
        if (payload == null) {
            endpoint.sendText(exchange, 400, "Invalid JSON body");
            return null;
        }

        List<?> uids;
        if (payload.get("uid") != null) {
            uids = Collections.singletonList(payload.get("uid"));
        } else if (payload.get("uids") instanceof List<?> list) {
            uids = list;
        } else {
            uids = List.of();
        }
        Set<String> targetUIDs = new LinkedHashSet<>();
        for (Object uid : uids) {
            if (uid instanceof String text && !text.isBlank()) {
                targetUIDs.add(text);
            }
        }
        if (targetUIDs.isEmpty()) {
            endpoint.sendText(exchange, 400, "Missing 'uid' or 'uids' parameter");
            return null;
        }
        return targetUIDs;
    }

    /**
     * Handles <b>POST /client/queue/adopt</b> requests.
     *
     * <p>Gives this node the queue rows another node owns, for retiring that node after its queue
     * files were moved here, or with "unowned": true the rows no node owns, which were created
     * before node ownership. Accepts a JSON body with either "fromNode" or "unowned": true, and an
     * optional "dryRun" (default false). Rows whose files are not on this node are listed under
     * "missingFiles"; rows still claimed, or changed meanwhile, under "notReady"; rows whose
     * payload cannot be read under "unreadable".
     */
    public void handleAdopt(HttpExchange exchange) throws IOException {
        if (!checkMethodAndAuth(exchange, "POST")) {
            return;
        }

        log.info("POST /client/queue/adopt from {}", exchange.getRemoteAddress());
        try {
            String body = ApiEndpointUtils.readBody(exchange.getRequestBody());
            if (body.isBlank()) {
                endpoint.sendText(exchange, 400, "Empty request body");
                return;
            }

            @SuppressWarnings("unchecked")
            Map<String, Object> payload = gson.fromJson(body, Map.class);
            if (payload == null) {
                endpoint.sendText(exchange, 400, "Invalid JSON body");
                return;
            }
            Object from = payload.get("fromNode");
            Object unowned = payload.getOrDefault("unowned", false);
            Object dryRunValue = payload.getOrDefault("dryRun", false);
            if (!(unowned instanceof Boolean adoptUnowned) || !(dryRunValue instanceof Boolean dryRun)) {
                endpoint.sendText(exchange, 400, "'unowned' and 'dryRun' must be true or false");
                return;
            }
            String fromNode = from instanceof String text && !text.isBlank() ? text.trim() : null;
            if (adoptUnowned ? fromNode != null : fromNode == null) {
                endpoint.sendText(exchange, 400, "Give either 'fromNode' or 'unowned': true");
                return;
            }

            PersistentQueue<RelaySession> queue = PersistentQueue.getInstance();
            String nodeId = queue.getNodeId();
            if (nodeId == null) {
                endpoint.sendText(exchange, 409, "This node's queue rows are not owned by nodes; set ROBIN_NODE_ID or queue.nodeId on a MariaDB or PostgreSQL queue");
                return;
            }
            if (nodeId.equals(fromNode)) {
                endpoint.sendText(exchange, 400, "A node cannot adopt its own rows");
                return;
            }

            QueueAdoption.Result result = QueueAdoption.adopt(queue, fromNode, dryRun, Instant.now().getEpochSecond());

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("status", "OK");
            response.put("nodeId", nodeId);
            response.put("fromNode", fromNode);
            response.put("unowned", adoptUnowned);
            response.put("dryRun", dryRun);
            response.put("adoptedCount", result.adopted().size());
            response.put("adopted", result.adopted());
            response.put("missingFiles", result.missingFiles());
            response.put("notReady", result.notReady());
            response.put("unreadable", result.unreadable());
            response.put("queueSize", queue.size());

            endpoint.sendJson(exchange, 200, reportGson.toJson(response));
        } catch (Exception e) {
            endpoint.sendInternalError(exchange, "/client/queue/adopt", e);
        }
    }

    /**
     * Handles <b>GET /client/queue/list</b> requests.
     *
     * <p>Lists the relay queue contents in a simple HTML table, or as JSON when the Accept header
     * asks for application/json.
     * <p>Supports pagination via query parameters: page (1-based) and limit (default 50), and
     * filters: state, protocol, retryMin, retryMax, node (the owning node), unowned=true (rows
     * no node owns) and search (part of the queue UID or session UID).
     */
    public void handleList(HttpExchange exchange) throws IOException {
        log.debug("GET /client/queue/list from {}", exchange.getRemoteAddress());

        if (!auth.isAuthenticated(exchange)) {
            auth.sendAuthRequired(exchange);
            return;
        }

        try {
            // Parse pagination parameters.
            Map<String, String> queryParams = ApiEndpointUtils.parseQuery(exchange.getRequestURI());
            int page = 1;
            int limit = 50;

            try {
                if (queryParams.containsKey("page")) {
                    page = Math.max(1, Integer.parseInt(queryParams.get("page")));
                }
                if (queryParams.containsKey("limit")) {
                    limit = Math.max(1, Math.min(1000, Integer.parseInt(queryParams.get("limit"))));
                }
            } catch (NumberFormatException e) {
                log.warn("Invalid pagination parameters: {}", e.getMessage());
            }

            PersistentQueue<RelaySession> queue = PersistentQueue.getInstance();
            QueueListFilter filter = QueueListFilter.activeOnly();
            if (queryParams.containsKey("state")) {
                String raw = queryParams.get("state");
                EnumSet<QueueItemState> states = EnumSet.noneOf(QueueItemState.class);
                for (String token : raw.split(",")) {
                    try {
                        states.add(QueueItemState.valueOf(token.trim().toUpperCase()));
                    } catch (IllegalArgumentException ignored) {
                    }
                }
                if (!states.isEmpty()) {
                    filter.setStates(states);
                }
            }
            if (queryParams.containsKey("protocol")) {
                filter.setProtocol(queryParams.get("protocol"));
            }
            if (queryParams.containsKey("retryMin")) {
                filter.setMinRetryCount(Integer.parseInt(queryParams.get("retryMin")));
            }
            if (queryParams.containsKey("retryMax")) {
                filter.setMaxRetryCount(Integer.parseInt(queryParams.get("retryMax")));
            }
            if (queryParams.containsKey("node")) {
                filter.setOwnerNode(queryParams.get("node"));
            }
            filter.setUnowned(Boolean.parseBoolean(queryParams.get("unowned")));
            filter.setSearch(queryParams.get("search"));

            // Calculate pagination in long, as a large page would overflow int and wrap to an earlier one.
            // Backends take an int offset, and no queue holds more items than that.
            int offset = (int) Math.min((long) (page - 1) * limit, Integer.MAX_VALUE - limit);
            QueuePage<RelaySession> listing = queue.list(offset, limit, filter);
            int total = Math.toIntExact(listing.total());
            int startIndex = offset;
            int endIndex = Math.min(startIndex + limit, total);
            int totalPages = (int) Math.ceil((double) total / limit);

            // Get page items.
            List<QueueItem<RelaySession>> items = listing.items();

            if (ApiEndpointUtils.acceptsJson(exchange)) {
                List<Map<String, Object>> rows = new ArrayList<>(items.size());
                for (QueueItem<RelaySession> item : items) {
                    rows.add(queueItemJson(item));
                }
                Map<String, Object> response = new LinkedHashMap<>();
                response.put("total", total);
                response.put("page", page);
                response.put("limit", limit);
                response.put("items", rows);
                endpoint.sendJson(exchange, 200, reportGson.toJson(response));
                return;
            }

            // Load HTML template from resources.
            String template = endpoint.readResourceFile("queue-list-ui.html");

            // Build rows using helper method.
            StringBuilder rows = new StringBuilder(Math.max(8192, items.size() * 256));
            for (int i = 0; i < items.size(); i++) {
                rows.append(buildQueueRow(items.get(i), startIndex + i + 1));
            }

            // Build pagination controls using helper method.
            String pagination = buildPaginationControls(page, totalPages, limit, filterQuery(queryParams));

            String html = template
                    .replace("{{TOTAL}}", String.valueOf(total))
                    .replace("{{PAGE}}", String.valueOf(page))
                    .replace("{{LIMIT}}", String.valueOf(limit))
                    .replace("{{TOTAL_PAGES}}", String.valueOf(totalPages))
                    .replace("{{SHOWING_FROM}}", String.valueOf(startIndex + 1))
                    .replace("{{SHOWING_TO}}", String.valueOf(endIndex))
                    .replace("{{PAGINATION}}", pagination)
                    .replace("{{ROWS}}", rows.toString());

            endpoint.sendHtml(exchange, 200, html);
        } catch (Exception e) {
            endpoint.sendInternalError(exchange, "/client/queue/list", e);
        }
    }

    /**
     * Builds the JSON fields of a queue item in the queue list.
     */
    private Map<String, Object> queueItemJson(QueueItem<RelaySession> item) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("uid", item.getUid());
        row.put("state", item.getState().name());
        row.put("ownerNode", item.getOwnerNode());
        row.put("claimOwner", item.getClaimOwner());
        row.put("claimedUntilEpochSeconds", item.getClaimedUntilEpochSeconds());
        row.put("nextAttemptAtEpochSeconds", item.getNextAttemptAtEpochSeconds());
        row.put("createdAtEpochSeconds", item.getCreatedAtEpochSeconds());
        row.put("updatedAtEpochSeconds", item.getUpdatedAtEpochSeconds());
        row.put("retryCount", item.getRetryCount());
        row.put("protocol", item.getProtocol());
        row.put("sessionUid", item.getSessionUid());
        row.put("lastError", item.getLastError());
        row.put("unreadable", item.isUnreadable());
        return row;
    }

    /**
     * Builds an HTML row for a relay session in the queue list.
     * <p>An item whose payload cannot be read shows what its row holds, so it can still be found
     * and deleted.
     */
    private String buildQueueRow(QueueItem<RelaySession> item, int rowNumber) {
        RelaySession relaySession = item.getPayload();
        Session session = relaySession != null ? relaySession.getSession() : null;
        List<MessageEnvelope> envs = session != null ? session.getEnvelopes() : null;
        int envCount = envs != null ? envs.size() : 0;

        // Recipients summary (first 5 unique, then +N).
        StringBuilder recipients = new StringBuilder();
        int added = 0;
        HashSet<String> seen = new HashSet<>();
        if (envs != null) {
            for (MessageEnvelope env : envs) {
                if (env == null) continue;
                for (String r : env.getRcpts()) {
                    if (seen.add(r)) {
                        if (added > 0) recipients.append(", ");
                        recipients.append(ApiEndpointUtils.escapeHtml(r));
                        added++;
                        if (added >= 5) break;
                    }
                }
                if (added >= 5) break;
            }
        }
        if (envs != null) {
            int totalRecipients = envs.stream().mapToInt(e -> e.getRcpts() != null ? e.getRcpts().size() : 0).sum();
            if (totalRecipients > added) {
                recipients.append(" … (+").append(totalRecipients - added).append(")");
            }
        }

        // Files summary (first 5 base names with tooltip of full path).
        StringBuilder files = new StringBuilder();
        int fadded = 0;
        if (envs != null) {
            for (MessageEnvelope env : envs) {
                if (env == null) continue;
                String f = env.getFile();
                if (f != null && !f.isBlank()) {
                    String base = Paths.get(f).getFileName().toString();
                    if (fadded > 0) files.append(", ");
                    files.append("<span title='").append(ApiEndpointUtils.escapeHtml(f)).append("'>")
                            .append(ApiEndpointUtils.escapeHtml(base)).append("</span>");
                    fadded++;
                    if (fadded >= 5) break;
                }
            }
        }

        if (relaySession == null) {
            recipients.append("Payload cannot be read");
        }

        String lastRetry = relaySession != null && relaySession.getLastRetryTime() > 0
                ? relaySession.getLastRetryDate() : "-";
        String sessionUID = session != null ? session.getUID()
                : item.getSessionUid() != null ? item.getSessionUid() : "-";
        String date = session != null ? session.getDate()
                : Instant.ofEpochSecond(item.getCreatedAtEpochSeconds()).toString();
        String protocol = relaySession != null ? relaySession.getProtocol()
                : item.getProtocol() != null ? item.getProtocol() : "-";
        int retryCount = relaySession != null ? relaySession.getRetryCount() : item.getRetryCount();
        String relayUID = item.getUid();

        // Load row template.
        String rowTemplate;
        try {
            rowTemplate = endpoint.readResourceFile("queue-list-row.html");
        } catch (IOException e) {
            log.error("Failed to load queue-list-row.html: {}", e.getMessage());
            // Fallback to inline template.
            rowTemplate = "<tr>" +
                    "<td class='checkbox-col'><input type='checkbox' class='row-checkbox' data-uid='{{RELAY_UID}}'/></td>" +
                    "<td class='nowrap'>{{ROW_NUMBER}}</td>" +
                    "<td class='mono'>{{SESSION_UID}}</td>" +
                    "<td>{{DATE}}</td>" +
                    "<td>{{PROTOCOL}}</td>" +
                    "<td>{{RETRY_COUNT}}</td>" +
                    "<td class='nowrap'>{{LAST_RETRY}}</td>" +
                    "<td>{{ENVELOPES}}</td>" +
                    "<td>{{RECIPIENTS}}</td>" +
                    "<td>{{FILES}}</td>" +
                    "<td class='actions nowrap'>" +
                    "<button class='btn-delete' data-uid='{{RELAY_UID}}'>Delete</button> " +
                    "<button class='btn-retry' data-uid='{{RELAY_UID}}'>Retry</button> " +
                    "<button class='btn-bounce' data-uid='{{RELAY_UID}}'>Bounce</button>" +
                    "</td>" +
                    "</tr>";
        }

        return rowTemplate
                .replace("{{RELAY_UID}}", ApiEndpointUtils.escapeHtml(relayUID))
                .replace("{{ROW_NUMBER}}", String.valueOf(rowNumber))
                .replace("{{SESSION_UID}}", ApiEndpointUtils.escapeHtml(sessionUID))
                .replace("{{DATE}}", ApiEndpointUtils.escapeHtml(date))
                .replace("{{PROTOCOL}}", ApiEndpointUtils.escapeHtml(protocol))
                .replace("{{RETRY_COUNT}}", String.valueOf(retryCount))
                .replace("{{LAST_RETRY}}", ApiEndpointUtils.escapeHtml(lastRetry))
                .replace("{{ENVELOPES}}", String.valueOf(envCount))
                .replace("{{RECIPIENTS}}", recipients.toString())
                .replace("{{FILES}}", files.toString());
    }

    /**
     * Builds the query of a listing's filters, which its page links keep so every page is
     * filtered as the first.
     */
    private static String filterQuery(Map<String, String> queryParams) {
        StringBuilder query = new StringBuilder();
        for (String name : LIST_FILTERS) {
            String value = queryParams.get(name);
            if (value != null) {
                query.append('&').append(name).append('=').append(URLEncoder.encode(value, StandardCharsets.UTF_8));
            }
        }
        return query.toString();
    }

    /**
     * Builds pagination controls HTML.
     *
     * @param filters The query of the listing's filters, see {@link #filterQuery}.
     */
    private String buildPaginationControls(int currentPage, int totalPages, int limit, String filters) {
        if (totalPages <= 1) {
            return "";
        }
        String query = "&limit=" + limit + filters;

        StringBuilder pagination = new StringBuilder();
        pagination.append("<div class='pagination'>");

        // Previous button.
        if (currentPage > 1) {
            pagination.append("<a href='?page=").append(currentPage - 1).append(query).append("'>&laquo; Previous</a> ");
        } else {
            pagination.append("<span class='disabled'>&laquo; Previous</span> ");
        }

        // Page numbers (show up to 9 pages around current).
        int startPage = Math.max(1, currentPage - 4);
        int endPage = Math.min(totalPages, currentPage + 4);

        if (startPage > 1) {
            pagination.append("<a href='?page=1").append(query).append("'>1</a> ");
            if (startPage > 2) {
                pagination.append("<span>...</span> ");
            }
        }

        for (int p = startPage; p <= endPage; p++) {
            if (p == currentPage) {
                pagination.append("<span class='current'>").append(p).append("</span> ");
            } else {
                pagination.append("<a href='?page=").append(p).append(query).append("'>").append(p).append("</a> ");
            }
        }

        if (endPage < totalPages) {
            if (endPage < totalPages - 1) {
                pagination.append("<span>...</span> ");
            }
            pagination.append("<a href='?page=").append(totalPages).append(query).append("'>").append(totalPages).append("</a> ");
        }

        // Next button.
        if (currentPage < totalPages) {
            pagination.append("<a href='?page=").append(currentPage + 1).append(query).append("'>Next &raquo;</a>");
        } else {
            pagination.append("<span class='disabled'>Next &raquo;</span>");
        }

        pagination.append("</div>");
        return pagination.toString();
    }
}
