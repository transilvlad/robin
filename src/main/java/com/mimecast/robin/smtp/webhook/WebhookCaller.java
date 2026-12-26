package com.mimecast.robin.smtp.webhook;

import com.google.gson.*;
import com.google.gson.stream.JsonReader;
import com.mimecast.robin.config.server.WebhookConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.MessageSource;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.security.DefaultTLSSocket;
import com.mimecast.robin.smtp.session.EmailDirection;
import com.mimecast.robin.smtp.session.Session;
import com.mimecast.robin.smtp.verb.Verb;
import com.mimecast.robin.util.GsonExclusionStrategy;
import com.mimecast.robin.util.Magic;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import javax.net.ssl.HttpsURLConnection;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Webhook caller service.
 *
 * <p>Handles HTTP calls to webhook endpoints with session payload as JSON.
 */
public class WebhookCaller implements WebhookCallerInterface {
    private static final Logger log = LogManager.getLogger(WebhookCaller.class);

    /**
     * Configures how the certificate of an HTTPS endpoint is checked.
     * <p>The payload carries message content and credentials, so the certificate must be trusted by the
     * trust manager of outbound TLS and match the host name, unless allowSelfSigned is on.
     *
     * @param connection The HttpURLConnection to configure.
     * @throws IOException If the trust manager cannot be used; the endpoint is not called then.
     */
    private static void configureSSLContext(HttpURLConnection connection) throws IOException {
        if (connection instanceof HttpsURLConnection httpsConnection) {
            try {
                httpsConnection.setSSLSocketFactory(DefaultTLSSocket.getClientContext().getSocketFactory());
            } catch (Exception e) {
                throw new IOException("TLS trust configuration unavailable: " + e.getMessage(), e);
            }
            if (Config.getServer().isAllowSelfSigned()) {
                httpsConnection.setHostnameVerifier((hostname, session) -> true);
            }
        }
    }

    /**
     * Calls webhook with connection and verb data.
     *
     * @param config     Webhook configuration.
     * @param connection Connection instance.
     * @param verb       Verb instance.
     * @return WebhookResponse.
     */
    @Override
    public WebhookResponse call(WebhookConfig config, Connection connection, Verb verb) {
        if (!config.isEnabled()) {
            return new WebhookResponse(200, "", true);
        }

        // Check if webhook direction matches session direction.
        if (!isDirectionMatched(config, connection.getSession().getDirection())) {
            return new WebhookResponse(200, "", true);
        }

        if (config.isWaitForResponse()) {
            return callSync(config, connection, verb);
        } else {
            callAsync(config, connection, verb);
            return new WebhookResponse(200, "", true);
        }
    }

    /**
     * Checks if webhook direction filter matches the session direction.
     *
     * @param config    Webhook configuration.
     * @param direction EmailDirection instance.
     * @return true if direction matches or is set to both, false otherwise.
     */
    private static boolean isDirectionMatched(WebhookConfig config, EmailDirection direction) {
        String configDirection = config.getDirection().toLowerCase();

        // "both" matches all directions.
        if ("both".equals(configDirection)) {
            return true;
        }

        // Get session direction and check for match.
        return configDirection.equals(direction.toString().toLowerCase());
    }

    /**
     * Calls webhook synchronously.
     *
     * @param config     Webhook configuration.
     * @param connection Connection instance.
     * @param verb       Verb instance.
     * @return WebhookResponse.
     */
    private static WebhookResponse callSync(WebhookConfig config, Connection connection, Verb verb) {
        try {
            return executeHttpRequest(config, connection, verb);
        } catch (Exception e) {
            log.error("Webhook call failed: {}", e.getMessage());
            if (config.isIgnoreErrors()) {
                return new WebhookResponse(200, "", true);
            }
            return new WebhookResponse(500, e.getMessage(), false);
        }
    }

    /**
     * Calls webhook asynchronously.
     *
     * @param config     Webhook configuration.
     * @param connection Connection instance.
     * @param verb       Verb instance.
     */
    private static void callAsync(WebhookConfig config, Connection connection, Verb verb) {
        CompletableFuture.runAsync(() -> {
            try {
                executeHttpRequest(config, connection, verb);
            } catch (Exception e) {
                if (!config.isIgnoreErrors()) {
                    log.error("Async webhook call failed: {}", e.getMessage());
                }
            }
        });
    }

    /**
     * Executes HTTP request to webhook.
     *
     * @param config     Webhook configuration.
     * @param connection Connection instance.
     * @param verb       Verb instance.
     * @return WebhookResponse.
     * @throws IOException If request fails.
     */
    private static WebhookResponse executeHttpRequest(WebhookConfig config, Connection connection, Verb verb) throws IOException {
        URI uri = URI.create(config.getUrl());
        HttpURLConnection conn = (HttpURLConnection) uri.toURL().openConnection();
        try {
            // Check the certificate of HTTPS connections as outbound TLS does.
            configureSSLContext(conn);

            // Set method and timeout.
            conn.setRequestMethod(config.getMethod());
            conn.setConnectTimeout(config.getTimeout());
            conn.setReadTimeout(config.getTimeout());

            // Set headers.
            addSessionHeaders(conn, connection.getSession());
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Accept", "application/json");

            // Add authentication.
            addAuthentication(conn, config, connection);

            // Add custom headers.
            addCustomHeaders(conn, config, connection);

            // Send payload for POST/PUT/PATCH.
            if ("POST".equalsIgnoreCase(config.getMethod()) ||
                    "PUT".equalsIgnoreCase(config.getMethod()) ||
                    "PATCH".equalsIgnoreCase(config.getMethod())) {

                conn.setDoOutput(true);
                String payload = buildPayload(config, connection, verb);

                try (OutputStream os = conn.getOutputStream()) {
                    byte[] input = payload.getBytes(StandardCharsets.UTF_8);
                    os.write(input, 0, input.length);
                }
            }

            // Get response.
            int statusCode = conn.getResponseCode();
            String responseBody = readResponse(conn, statusCode);

            return new WebhookResponse(statusCode, responseBody, statusCode >= 200 && statusCode < 300);

        } finally {
            conn.disconnect();
        }
    }

    /**
     * Adds session headers to connection.
     *
     * @param conn    HTTP connection.
     * @param session Session instance.
     */
    private static void addSessionHeaders(HttpURLConnection conn, Session session) {
        conn.setRequestProperty("Hostname", Config.getServer().getHostname());
        conn.setRequestProperty("Direction", session.getDirection().toString());
        conn.setRequestProperty("UID", session.getUID());
        conn.setRequestProperty("TLS", String.valueOf(session.isStartTls()));
        if (session.getHelo() != null)
            conn.setRequestProperty("HELO", session.getHelo());
        if (session.getEhlo() != null)
            conn.setRequestProperty("EHLO", session.getEhlo());
        if (session.getLhlo() != null)
            conn.setRequestProperty("LHLO", session.getLhlo());
        if (session.isSecurePort())
            conn.setRequestProperty("Secure", "true");
        if (session.getUsername() != null)
            conn.setRequestProperty("Username", session.getUsername());
        conn.setRequestProperty("SenderIP", session.getFriendAddr());
        conn.setRequestProperty("SenderRDNS", session.getFriendRdns());
    }

    /**
     * Adds authentication to connection.
     *
     * @param conn       HTTP connection.
     * @param config     Webhook configuration.
     * @param connection Connection instance.
     */
    private static void addAuthentication(HttpURLConnection conn, WebhookConfig config, Connection connection) {
        String authType = config.getAuthType();
        String authValue = Magic.configMagicReplace(config.getAuthValue(), connection.getSession());

        if ("basic".equalsIgnoreCase(authType) && !authValue.isEmpty()) {
            String encoded = java.util.Base64.getEncoder().encodeToString(authValue.getBytes(StandardCharsets.UTF_8));
            conn.setRequestProperty("Authorization", "Basic " + encoded);
        } else if ("bearer".equalsIgnoreCase(authType) && !authValue.isEmpty()) {
            setConfiguredHeader(conn, "Authorization", "Bearer " + authValue);
        }
    }

    /**
     * Adds the configured headers to connection.
     *
     * @param conn       HTTP connection.
     * @param config     Webhook configuration.
     * @param connection Connection instance.
     */
    private static void addCustomHeaders(HttpURLConnection conn, WebhookConfig config, Connection connection) {
        Map<String, String> headers = config.getHeaders();
        if (headers != null) {
            for (Map.Entry<String, String> header : headers.entrySet()) {
                setConfiguredHeader(conn, header.getKey(), Magic.configMagicReplace(header.getValue(), connection.getSession()));
            }
        }
    }

    /**
     * Sets a header whose value may be a secret, which the error for one that is not valid must not show.
     */
    private static void setConfiguredHeader(HttpURLConnection conn, String name, String value) {
        try {
            conn.setRequestProperty(name, value);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid name or value of HTTP header: " + name);
        }
    }

    /**
     * Builds JSON payload.
     *
     * @param config     Webhook configuration.
     * @param connection Connection instance.
     * @param verb       Verb instance.
     * @return JSON string.
     */
    /**
     * Shared Gson instance for webhook payloads.
     * <p>Gson is thread-safe and the exclusion strategies are stateless.
     */
    private static final Gson PAYLOAD_GSON = new GsonBuilder()
            // Exclude heavy, sensitive or irrelevant fields from Session and TransactionList.
            .setExclusionStrategies(new GsonExclusionStrategy())
            // Exclude sessionTransactionList field from Session to avoid heavy payloads.
            .setExclusionStrategies(new ExclusionStrategy() {
                @Override
                public boolean shouldSkipField(FieldAttributes fieldAttributes) {
                    return fieldAttributes.getName().equalsIgnoreCase("sessionTransactionList");
                }

                @Override
                public boolean shouldSkipClass(Class<?> aClass) {
                    return true;
                }
            })
            .create();

    private static String buildPayload(WebhookConfig config, Connection connection, Verb verb) {
        Gson gson = PAYLOAD_GSON;

        JsonObject payload = new JsonObject();

        if (config.isIncludeSession() && connection.getSession() != null) {
            var session = connection.getSession().clone().clearEnvelopes();
            payload.add("session", gson.toJsonTree(session));
        }

        if (config.isIncludeEnvelope() && connection.getSession() != null && !connection.getSession().getEnvelopes().isEmpty()) {
            payload.add("envelope", gson.toJsonTree(connection.getSession().getEnvelopes().getLast()));
        }

        if (config.isIncludeVerb() && verb != null) {
            JsonObject verbObj = new JsonObject();
            verbObj.addProperty("command", verb.getCommand());
            verbObj.addProperty("key", verb.getKey());
            verbObj.addProperty("verb", verb.getVerb());
            payload.add("verb", verbObj);
        }

        return gson.toJson(payload);
    }

    /**
     * Reads HTTP response.
     *
     * @param conn       HTTP connection.
     * @param statusCode Status code.
     * @return Response body string.
     * @throws IOException If reading fails.
     */
    private static String readResponse(HttpURLConnection conn, int statusCode) throws IOException {
        BufferedReader reader;
        if (statusCode >= 200 && statusCode < 300) {
            reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
        } else {
            InputStream error = conn.getErrorStream();
            if (error == null) {
                return ""; // An error reply without a body.
            }
            reader = new BufferedReader(new InputStreamReader(error, StandardCharsets.UTF_8));
        }

        StringBuilder response = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            response.append(line);
        }
        reader.close();

        return response.toString();
    }

    /**
     * Extracts SMTP response from webhook response body.
     *
     * @param body Response body.
     * @return SMTP response string or null.
     */
    @SuppressWarnings("deprecation")
    @Override
    public String extractSmtpResponse(String body) {
        if (body == null) {
            return null;
        }
        String trimmed = body.trim();
        if (trimmed.isEmpty()) {
            return null;
        }

        // Quick heuristic: Must look like a JSON object or array.
        boolean looksLikeJson = (trimmed.startsWith("{") && trimmed.endsWith("}")) || (trimmed.startsWith("[") && trimmed.endsWith("]"));
        if (!looksLikeJson) {
            return null; // Avoid parsing obvious non-JSON (e.g., HTML/text responses)
        }

        try {
            JsonReader reader = new JsonReader(new StringReader(trimmed));
            // Use new Strictness API when available; fallback to legacy setLenient.
            try {
                reader.setStrictness(Strictness.LENIENT);
            } catch (Throwable t) {
                try {
                    reader.setLenient(true);
                } catch (Throwable ignore) { /* ignore */ }
            }

            JsonElement element = JsonParser.parseReader(reader);
            if (element != null && element.isJsonObject()) {
                JsonObject json = element.getAsJsonObject();
                if (json.has("smtpResponse") && !json.get("smtpResponse").isJsonNull()) {
                    return json.get("smtpResponse").getAsString();
                }
            }
        } catch (Exception e) {
            // Downgrade to debug; trace original body for diagnostics.
            log.debug("Webhook response is not valid JSON or missing smtpResponse: {}", e.getMessage());
            log.trace("Response was: {}", body);
        }

        return null;
    }

    /**
     * Calls RAW webhook with email content as text/plain.
     * Email content is read from the connection's envelope message stream.
     *
     * @param config     Webhook configuration.
     * @param connection Connection instance.
     * @return WebhookResponse.
     */
    @Override
    public WebhookResponse callRaw(WebhookConfig config, Connection connection) {
        if (!config.isEnabled() || config.getUrl().isEmpty()) {
            return new WebhookResponse(200, "", true);
        }

        if (config.isWaitForResponse()) {
            return callRawSync(config, connection);
        } else {
            callRawAsync(config, connection);
            return new WebhookResponse(200, "", true);
        }
    }

    /**
     * Calls RAW webhook synchronously.
     *
     * @param config     Webhook configuration.
     * @param connection Connection instance.
     * @return WebhookResponse.
     */
    private static WebhookResponse callRawSync(WebhookConfig config, Connection connection) {
        try {
            MessageEnvelope envelope = lastEnvelope(connection);
            var response = executeRawHttpRequest(config, connection, envelope, envelope != null ? envelope.getMessageSource() : null);
            if (config.isIgnoreErrors()) {
                return new WebhookResponse(200, "", true);
            }
            return response;
        } catch (Exception e) {
            log.error("RAW webhook call failed: {}", e.getMessage());
            if (config.isIgnoreErrors()) {
                return new WebhookResponse(200, "", true);
            }
            return new WebhookResponse(500, e.getMessage(), false);
        }
    }

    /**
     * Calls RAW webhook asynchronously.
     *
     * @param config     Webhook configuration.
     * @param connection Connection instance.
     */
    private static void callRawAsync(WebhookConfig config, Connection connection) {
        // The client may start another message, or leave, before the call runs: it keeps the envelope of its
        // message and a reference on the content, which is deleted once the reply is sent otherwise.
        MessageEnvelope envelope = lastEnvelope(connection);
        MessageSource source = envelope != null && envelope.getMessageSource() != null
                ? envelope.getMessageSource().acquire() : null;
        try {
            CompletableFuture.runAsync(() -> {
                try {
                    executeRawHttpRequest(config, connection, envelope, source);
                } catch (Exception e) {
                    log.error("Async RAW webhook call failed: {}", e.getMessage());
                } finally {
                    if (source != null) {
                        source.release();
                    }
                }
            });
        } catch (RuntimeException e) {
            if (source != null) {
                source.release();
            }
            throw e;
        }
    }

    /**
     * Gets the envelope of the message just received.
     *
     * @param connection Connection instance.
     * @return MessageEnvelope instance or null if none.
     */
    private static MessageEnvelope lastEnvelope(Connection connection) {
        var envelopes = connection.getSession().getEnvelopes();
        return envelopes.isEmpty() ? null : envelopes.getLast();
    }

    /**
     * Executes RAW HTTP request to webhook.
     *
     * @param config     Webhook configuration.
     * @param connection Connection instance.
     * @param envelope   Envelope of the message, null if none.
     * @param source     Content of the message, null to read it from the envelope.
     * @return WebhookResponse.
     * @throws IOException If request fails.
     */
    private static WebhookResponse executeRawHttpRequest(WebhookConfig config, Connection connection,
                                                         MessageEnvelope envelope, MessageSource source) throws IOException {
        URI uri = URI.create(config.getUrl());
        HttpURLConnection conn = (HttpURLConnection) uri.toURL().openConnection();

        try {
            // Check the certificate of HTTPS connections as outbound TLS does.
            configureSSLContext(conn);

            // Set method and timeout.
            conn.setRequestMethod(config.getMethod());
            conn.setConnectTimeout(config.getTimeout());
            conn.setReadTimeout(config.getTimeout());

            // Set headers.
            addSessionHeaders(conn, connection.getSession());
            if (envelope != null) {
                conn.setRequestProperty("Sender", envelope.getMail());
                conn.setRequestProperty("Recipients", String.join(",", envelope.getRcpts()));
            } else {
                log.error("No envelope available for RAW webhook call");
            }
            conn.setRequestProperty("Content-Type", "text/plain; charset=utf-8");
            if (config.isBase64()) {
                conn.setRequestProperty("Content-Transfer-Encoding", "base64");
            }
            conn.setRequestProperty("Accept", "application/json");

            // Add authentication.
            addAuthentication(conn, config, connection);

            // Add custom headers.
            addCustomHeaders(conn, config, connection);

            // Send email content for POST/PUT/PATCH.
            if ("POST".equalsIgnoreCase(config.getMethod()) ||
                    "PUT".equalsIgnoreCase(config.getMethod()) ||
                    "PATCH".equalsIgnoreCase(config.getMethod())) {

                conn.setDoOutput(true);

                // Read email content from the envelope's message stream.
                // Supports both in-memory and file-backed messages via MessageSource.
                if (envelope == null) {
                    throw new IOException("No envelope available for raw webhook");
                }
                InputStream emailStream = source != null ? source.openStream() : envelope.openMessageStream();
                if (emailStream == null) {
                    throw new IOException("No email content available for raw webhook");
                }
                sendRawEmailContent(conn, emailStream, config.isBase64());
            }

            // Get response.
            int statusCode = conn.getResponseCode();
            String responseBody = readResponse(conn, statusCode);

            boolean success = statusCode >= 200 && statusCode < 300;
            if (success) {
                log.info("RAW webhook called successfully: {} - Status: {}", config.getUrl(), statusCode);
            } else {
                log.error("RAW webhook refused the message: {} - Status: {}", config.getUrl(), statusCode);
            }
            return new WebhookResponse(statusCode, responseBody, success);

        } finally {
            conn.disconnect();
        }
    }


    /**
     * Sends raw email content to webhook.
     *
     * @param conn        HTTP connection.
     * @param emailStream InputStream for email content (file-backed or in-memory).
     * @param base64      Whether to base64 encode content.
     * @throws IOException If reading or writing fails.
     */
    private static void sendRawEmailContent(HttpURLConnection conn, InputStream emailStream, boolean base64) throws IOException {
        try (OutputStream os = conn.getOutputStream();
             InputStream is = emailStream) {

            if (base64) {
                // Base64 encode the content.
                byte[] buffer = new byte[8192];
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                int bytesRead;
                while ((bytesRead = is.read(buffer)) != -1) {
                    baos.write(buffer, 0, bytesRead);
                }
                byte[] encoded = java.util.Base64.getEncoder().encode(baos.toByteArray());
                os.write(encoded);
            } else {
                // Send raw content.
                byte[] buffer = new byte[8192];
                int bytesRead;
                while ((bytesRead = is.read(buffer)) != -1) {
                    os.write(buffer, 0, bytesRead);
                }
            }
        }
    }
}
