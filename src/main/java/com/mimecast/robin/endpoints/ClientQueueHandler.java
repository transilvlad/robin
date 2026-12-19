package com.mimecast.robin.endpoints;

import com.google.gson.Gson;
import com.mimecast.robin.config.client.CaseConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Factories;
import com.mimecast.robin.mime.EmailBuilder;
import com.mimecast.robin.queue.PersistentQueue;
import com.mimecast.robin.queue.QueueFiles;
import com.mimecast.robin.queue.RelaySession;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.session.Session;
import com.mimecast.robin.util.Magic;
import com.sun.net.httpserver.HttpExchange;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Handler for the /client/queue endpoint.
 *
 * <p>Accepts JSON/JSON5 case definitions or raw EML uploads and enqueues
 * them as {@link RelaySession} objects for later delivery.
 *
 * <p>Supports two input modes:
 * <ul>
 *   <li><b>JSON body:</b> Full case definition with envelopes, routing, etc.</li>
 *   <li><b>Raw upload:</b> EML file with mail/rcpt query parameters.</li>
 * </ul>
 *
 * <p>Optional query parameters for overrides:
 * <ul>
 *   <li><b>protocol:</b> Override relay protocol (default from server config).</li>
 *   <li><b>mailbox:</b> Override Dovecot folder delivery target.</li>
 * </ul>
 */
public class ClientQueueHandler implements ApiHandler {
    private static final Logger log = LogManager.getLogger(ClientQueueHandler.class);
    private static final String PATH = "/client/queue";

    private final HttpEndpoint endpoint;
    private final HttpAuth auth;
    private final Path caseFilesPath;

    /**
     * Constructs a new ClientQueueHandler.
     *
     * @param endpoint      The parent HTTP endpoint for response utilities.
     * @param auth          The authentication handler.
     * @param caseFilesPath Directory JSON cases may read local files from, or null to allow none.
     */
    public ClientQueueHandler(HttpEndpoint endpoint, HttpAuth auth, Path caseFilesPath) {
        this.endpoint = endpoint;
        this.auth = auth;
        this.caseFilesPath = caseFilesPath;
    }

    @Override
    public String getPath() {
        return PATH;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            log.debug("Rejecting non-POST request to {}: method={}", PATH, exchange.getRequestMethod());
            endpoint.sendText(exchange, 405, "Method Not Allowed");
            return;
        }

        if (!auth.isAuthenticated(exchange)) {
            auth.sendAuthRequired(exchange);
            return;
        }

        log.info("POST {} from {}", PATH, exchange.getRemoteAddress());
        try {
            if (ApiEndpointUtils.isRawUploadRequest(exchange)) {
                handleRawUpload(exchange);
                return;
            }

            handleJsonBody(exchange);
        } catch (Exception e) {
            endpoint.sendInternalError(exchange, PATH, e);
        }
    }

    /**
     * Handles JSON body requests containing case definitions.
     *
     * @param exchange HTTP exchange containing request and response.
     * @throws IOException If an I/O error occurs.
     */
    @SuppressWarnings("unchecked")
    private void handleJsonBody(HttpExchange exchange) throws IOException {
        Map<String, String> query = ApiEndpointUtils.parseQuery(exchange.getRequestURI());

        String protocolOverride = query.getOrDefault("protocol",
                Config.getServer().getRelay().getStringProperty("protocol", "ESMTP"));
        String mailboxOverride = query.getOrDefault("mailbox",
                Config.getServer().getDovecot().getSaveLda().getInboxFolder());
        log.debug("{} overrides: protocol={}, mailbox={}", PATH, protocolOverride, mailboxOverride);

        String body = ApiEndpointUtils.readBody(exchange.getRequestBody());
        if (body.isBlank()) {
            log.info("{} empty request body", PATH);
            endpoint.sendText(exchange, 400, "Empty request body");
            return;
        }
        log.debug("{} body length: {} bytes", PATH, body.getBytes(StandardCharsets.UTF_8).length);
        String processed = Magic.streamMagicReplace(body);

        Map<String, Object> map = new Gson().fromJson(processed, Map.class);
        if (map == null || map.isEmpty()) {
            log.info("{} invalid JSON body", PATH);
            endpoint.sendText(exchange, 400, "Invalid JSON body");
            return;
        }
        if (CaseFiles.refused(endpoint, exchange, map, caseFilesPath)) {
            return;
        }

        CaseConfig caseConfig = ApiEndpointUtils.buildCaseConfig(map);

        Session session = Factories.getSession();
        session.map(caseConfig);
        log.info("Queueing session: sessionUID={}, envelopes={}",
                session.getUID(), session.getEnvelopes() != null ? session.getEnvelopes().size() : 0);

        String missing = materializeMessages(session);
        if (missing != null) {
            endpoint.sendText(exchange, 400, missing);
            return;
        }

        RelaySession relaySession = new RelaySession(session)
                .setProtocol(protocolOverride)
                .setMailbox(mailboxOverride);

        if (!QueueFiles.persistEnvelopeFiles(relaySession)) {
            endpoint.sendText(exchange, 507, "Insufficient Storage");
            return;
        }

        PersistentQueue<RelaySession> queue = PersistentQueue.getInstance();
        queue.enqueue(relaySession);
        long size = queue.size();
        log.info("Relay session queued: protocol={}, mailbox={}, queueSize={}", protocolOverride, mailboxOverride, size);

        Map<String, Object> response = new HashMap<>();
        response.put("status", "QUEUED");
        response.put("uid", relaySession.getUID());
        response.put("queueSize", size);
        response.put("session", session);

        String json = ApiEndpointUtils.getGson().toJson(response);
        endpoint.sendJson(exchange, 202, json);
        log.debug("{} responded 202, bytes={}", PATH, json.getBytes(StandardCharsets.UTF_8).length);
    }

    /**
     * Builds the message of each envelope that has no stored source yet, as the client would when
     * sending: from {@code mime}, then {@code folder}, then {@code subject} and {@code message}.
     * The queue stores messages, not the instructions to build them.
     *
     * @param session Session mapped from the case.
     * @return Error for a case or envelope with nothing to send, or null.
     * @throws IOException If a MIME message cannot be built.
     */
    static String materializeMessages(Session session) throws IOException {
        List<MessageEnvelope> envelopes = session.getEnvelopes();
        // The case mapper drops envelopes without a file, folder, mime, or subject and message.
        if (envelopes == null || envelopes.isEmpty()) {
            return "Case has no message to queue: set file, folder, mime, or subject and message";
        }
        for (int i = 0; i < envelopes.size(); i++) {
            MessageEnvelope envelope = envelopes.get(i);
            if (envelope == null) {
                continue;
            }
            if (envelope.getMime() != null && !envelope.getMime().isEmpty()) {
                ByteArrayOutputStream message = new ByteArrayOutputStream();
                new EmailBuilder(session, envelope).buildMime().writeTo(message);
                envelope.setBytes(message.toByteArray());
            } else if (envelope.hasMessageSource()) {
                continue;
            } else if (envelope.getFolder() != null) {
                envelope.setFile(envelope.getFolderFile());
            } else if (envelope.getMessage() != null) {
                envelope.setBytes((envelope.buildHeaders() + "\r\n" + envelope.getMessage())
                        .getBytes(StandardCharsets.UTF_8));
            } else {
                return "Envelope " + i + " has no message: set file, folder, mime, or subject and message";
            }
        }
        return null;
    }

    /**
     * Handles raw EML file uploads.
     *
     * @param exchange HTTP exchange containing the upload.
     * @throws IOException If an I/O error occurs.
     */
    private void handleRawUpload(HttpExchange exchange) throws IOException {
        Map<String, String> query = ApiEndpointUtils.parseQuery(exchange.getRequestURI());
        String mail = query.getOrDefault("mail", "").trim();
        List<String> rcpts = ApiEndpointUtils.parseRecipients(query.get("rcpt"));
        if (mail.isBlank() || rcpts.isEmpty()) {
            endpoint.sendText(exchange, 400, "Missing required query parameters: mail and rcpt");
            return;
        }

        byte[] emlBytes = ApiEndpointUtils.readUploadedEmlBytes(exchange);
        if (emlBytes.length == 0) {
            endpoint.sendText(exchange, 400, "Empty upload body");
            return;
        }

        String uploadedPath = ApiEndpointUtils.persistUploadedEml(mail, emlBytes, query.get("filename"));

        Map<String, Object> envelope = new HashMap<>();
        envelope.put("mail", mail);
        envelope.put("rcpt", rcpts);
        envelope.put("file", uploadedPath);

        Map<String, Object> caseMap = new HashMap<>();
        caseMap.put("envelopes", List.of(envelope));

        String route = query.get("route");
        if (route != null && !route.isBlank()) {
            caseMap.put("route", route);
        }

        CaseConfig caseConfig = ApiEndpointUtils.buildCaseConfig(caseMap);
        Session session = Factories.getSession();
        session.map(caseConfig);

        String protocolOverride = query.getOrDefault("protocol",
                Config.getServer().getRelay().getStringProperty("protocol", "ESMTP"));
        String mailboxOverride = query.getOrDefault("mailbox",
                Config.getServer().getDovecot().getSaveLda().getInboxFolder());

        RelaySession relaySession = new RelaySession(session)
                .setProtocol(protocolOverride)
                .setMailbox(mailboxOverride);

        if (!QueueFiles.persistEnvelopeFiles(relaySession)) {
            endpoint.sendText(exchange, 507, "Insufficient Storage");
            return;
        }

        PersistentQueue<RelaySession> queue = PersistentQueue.getInstance();
        queue.enqueue(relaySession);
        long size = queue.size();

        Map<String, Object> response = new HashMap<>();
        response.put("status", "QUEUED");
        response.put("uid", relaySession.getUID());
        response.put("queueSize", size);
        response.put("session", session);
        response.put("uploadedFile", uploadedPath);
        endpoint.sendJson(exchange, 202, ApiEndpointUtils.getGson().toJson(response));
    }
}
