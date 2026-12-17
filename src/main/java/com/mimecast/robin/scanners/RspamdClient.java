package com.mimecast.robin.scanners;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.reflect.TypeToken;
import com.mimecast.robin.http.SpreadDns;
import com.mimecast.robin.smtp.session.EmailDirection;
import okhttp3.*;
import okhttp3.EventListener;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * Rspamd antispam scanner client.
 * <p>
 * This class provides functionality to scan emails for spam and phishing
 * using the Rspamd service through HTTP/REST API.
 */
public class RspamdClient {
    private static final Logger log = LogManager.getLogger(RspamdClient.class);

    private static final String DEFAULT_HOST = "localhost";
    private static final int DEFAULT_PORT = 11333;
    private static final String SCHEME = "http";
    private static final String SCAN_ENDPOINT = "/checkv2";
    private static final MediaType APPLICATION_OCTET_STREAM = MediaType.parse("application/octet-stream");
    private static final int DEFAULT_TIMEOUT_SECONDS = 30;
    private static final Double DEFAULT_SPAM_SCORE = 7.0;

    /**
     * Resolves the Rspamd host for new connections.
     * <p>New connections go to each address of the host name in turn, and move on to the next
     * address within a quarter second when one does not connect, so one name can front several
     * Rspamd daemons. An address whose scan timed out is tried last for a minute.
     */
    private static final SpreadDns SHARED_DNS = new SpreadDns();

    /**
     * Keep-alive connections to the Rspamd daemons, shared by all scans that use the shared resolver.
     */
    private static final ConnectionPool SHARED_POOL = new ConnectionPool();

    /**
     * Shared HTTP client.
     * <p>OkHttpClient instances own their dispatcher and connection pool; sharing one
     * across scans preserves keep-alive connections to the Rspamd daemon.
     */
    private static final OkHttpClient SHARED_HTTP_CLIENT = new OkHttpClient.Builder()
            .connectionPool(SHARED_POOL)
            .dns(SHARED_DNS)
            .eventListenerFactory(listeners(SHARED_DNS, SHARED_POOL))
            .connectTimeout(DEFAULT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(DEFAULT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(DEFAULT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build();

    private static final Gson SHARED_GSON = new Gson();

    private final String baseUrl;
    private final OkHttpClient httpClient;
    private final Gson gson;

    private EmailDirection emailDirection;
    private boolean spfScanEnabled;
    private boolean dkimScanEnabled;
    private boolean dmarcScanEnabled;

    // SMTP session context passed to Rspamd for SPF/DKIM/DMARC checks.
    private String senderIp;
    private String senderHelo;
    private String senderHostname;
    private String envelopeFrom;
    private List<String> envelopeRecipients = List.of();
    private String authenticatedUser;
    private String queueId;
    private String settingsId;

    private Map<String, Object> lastScanResult;

    /**
     * Constructor with default host and port.
     * <p>
     * Uses localhost:11333 which is the default for Rspamd daemon.
     */
    public RspamdClient() {
        this(DEFAULT_HOST, DEFAULT_PORT);
    }

    /**
     * Constructor with specific host and port.
     *
     * @param host The Rspamd server host.
     * @param port The Rspamd server port.
     */
    public RspamdClient(String host, int port) {
        this(host, port, DEFAULT_TIMEOUT_SECONDS);
    }

    /**
     * Creates a client with a bounded total scan timeout.
     *
     * @param host Rspamd hostname.
     * @param port Rspamd port.
     * @param timeoutSeconds Positive scan timeout in seconds.
     */
    public RspamdClient(String host, int port, int timeoutSeconds) {
        this(host, port, timeoutSeconds, SHARED_DNS);
    }

    /**
     * Creates a client that resolves the host name with the given resolver.
     *
     * @param host Rspamd hostname.
     * @param port Rspamd port.
     * @param timeoutSeconds Positive scan timeout in seconds.
     * @param dns Resolves the host name for each new connection.
     */
    RspamdClient(String host, int port, int timeoutSeconds, SpreadDns dns) {
        if (timeoutSeconds <= 0) {
            throw new IllegalArgumentException("Rspamd timeout must be positive");
        }
        this.baseUrl = String.format("%s://%s:%d", SCHEME, host, port);
        // Connections are reused only by calls with the resolver that opened them, so another resolver
        // gets a pool of its own, which a timeout of the other's calls leaves alone.
        ConnectionPool pool = dns == SHARED_DNS ? SHARED_POOL : new ConnectionPool();
        this.httpClient = SHARED_HTTP_CLIENT.newBuilder()
                .connectionPool(pool)
                .dns(dns)
                .eventListenerFactory(listeners(dns, pool))
                .connectTimeout(timeoutSeconds, TimeUnit.SECONDS)
                .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
                .writeTimeout(timeoutSeconds, TimeUnit.SECONDS)
                .callTimeout(timeoutSeconds, TimeUnit.SECONDS)
                .build();
        this.gson = SHARED_GSON;
        // Initialize default values for email scanning options
        this.emailDirection = EmailDirection.INBOUND;
        this.spfScanEnabled = true;
        this.dkimScanEnabled = true;
        this.dmarcScanEnabled = true;
        log.debug("Rspamd client initialized with {}:{}", host, port);
    }

    /**
     * Gets the listeners of each call: one tells the resolver which addresses did not answer in time,
     * and one closes the idle keep-alive connections when a call times out.
     * <p>The pool reuses an idle connection without resolving the name again, so without this each idle
     * connection to a daemon that stopped answering would hold up a scan for the whole timeout. Idle
     * connections to the daemons that answer are closed too, which costs them a new connection only.
     * Connections in use are left to finish.
     *
     * @param dns  Resolver of the client.
     * @param pool Connections of the client.
     * @return Listener factory.
     */
    private static EventListener.Factory listeners(SpreadDns dns, ConnectionPool pool) {
        EventListener.Factory timeouts = dns.timeouts();
        EventListener evictOnTimeout = new EventListener() {
            @Override
            public void callFailed(Call call, IOException ioe) {
                if (ioe instanceof InterruptedIOException) {
                    pool.evictAll();
                }
            }
        };
        return call -> timeouts.create(call).plus(evictOnTimeout);
    }

    /**
     * Ping the Rspamd server to check if it's available.
     *
     * @return True if the server responded successfully, false otherwise.
     */
    public boolean ping() {
        try {
            Request request = new Request.Builder()
                    .url(baseUrl + "/ping")
                    .build();

            try (Response response = httpClient.newCall(request).execute()) {
                boolean success = response.isSuccessful();
                if (success) {
                    log.debug("Rspamd server ping successful");
                } else {
                    log.error("Rspamd server ping failed with status: {}", response.code());
                }
                return success;
            }
        } catch (Exception e) {
            log.error("Failed to ping Rspamd server: {}", e.getMessage());
            return false;
        }
    }

    /**
     * Get the Rspamd server version and statistics.
     *
     * @return The server info as a JsonObject or empty if unable to retrieve.
     */
    public Optional<JsonObject> getInfo() {
        try {
            Request request = new Request.Builder()
                    .url(baseUrl + "/info")
                    .build();

            try (Response response = httpClient.newCall(request).execute()) {
                if (!response.isSuccessful()) {
                    log.error("Failed to get Rspamd server info: HTTP {}", response.code());
                    return Optional.empty();
                }

                String body = response.body() != null ? response.body().string() : "";
                JsonObject info = gson.fromJson(body, JsonObject.class);
                log.debug("Rspamd server info retrieved: {}", info);
                return Optional.of(info);
            }
        } catch (Exception e) {
            log.error("Failed to get Rspamd server info: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Scan a file for.
     *
     * @param file The file to scan.
     * @return The scan result as a Map with detected issues.
     * @throws IOException If the file cannot be read.
     */
    public Map<String, Object> scanFile(File file) throws IOException {
        lastScanResult = null;
        log.debug("Scanning file: {}", file.getAbsolutePath());
        requireReadable(file);
        // Streams the file to Rspamd without buffering it in memory.
        return scan(RequestBody.create(file, APPLICATION_OCTET_STREAM));
    }

    /**
     * Scan a byte array.
     *
     * @param bytes The byte array to scan.
     * @return The scan result as a Map with detected issues.
     */
    public Map<String, Object> scanBytes(byte[] bytes) {
        log.debug("Scanning byte array of {} bytes", bytes.length);
        return scan(RequestBody.create(bytes, APPLICATION_OCTET_STREAM));
    }

    /**
     * Scan an input stream.
     *
     * @param inputStream The input stream to scan.
     * @return The scan result as a Map with detected issues.
     */
    public Map<String, Object> scanStream(InputStream inputStream) {
        lastScanResult = null;
        try {
            byte[] content = inputStream.readAllBytes();
            log.debug("Scanning input stream with {} bytes", content.length);
            return scan(RequestBody.create(content, APPLICATION_OCTET_STREAM));
        } catch (IOException e) {
            throw new UncheckedIOException("Unable to read message for Rspamd scan", e);
        }
    }

    /**
     * Executes a scan request with the given body.
     *
     * @param body Request body with the email content.
     * @return The scan result as a Map with detected issues.
     */
    private Map<String, Object> scan(RequestBody body) {
        lastScanResult = null;
        try {
            Request.Builder requestBuilder = new Request.Builder()
                    .url(baseUrl + SCAN_ENDPOINT)
                    .header("Flags", "milter")
                    .header("MTA-Tag", emailDirection.name().toLowerCase(Locale.ROOT))
                    .post(body);

            // Standard Rspamd /checkv2 SMTP context headers.
            // Without IP/Helo/From, Rspamd cannot perform SPF (it has no sender IP).
            if (senderIp != null && !senderIp.isEmpty()) requestBuilder.addHeader("IP", senderIp);
            if (senderHelo != null && !senderHelo.isEmpty()) requestBuilder.addHeader("Helo", senderHelo);
            if (senderHostname != null && !senderHostname.isEmpty()) requestBuilder.addHeader("Hostname", senderHostname);
            if (envelopeFrom != null && !envelopeFrom.isEmpty()) requestBuilder.addHeader("From", envelopeFrom);
            for (String recipient : envelopeRecipients) {
                requestBuilder.addHeader("RCPT", recipient);
            }
            if (authenticatedUser != null && !authenticatedUser.isBlank()) {
                requestBuilder.header("User", authenticatedUser);
            }
            if (queueId != null) {
                requestBuilder.header("Queue-Id", queueId);
            }
            if (settingsId != null && !settingsId.isBlank()) {
                requestBuilder.header("Settings-ID", settingsId);
            }
            List<String> disabledGroups = new ArrayList<>();
            if (!spfScanEnabled) disabledGroups.add("spf");
            if (!dmarcScanEnabled) disabledGroups.add("dmarc");
            Map<String, Object> settings = new LinkedHashMap<>();
            if (!disabledGroups.isEmpty()) {
                settings.put("groups_disabled", disabledGroups);
            }
            if (!dkimScanEnabled) {
                // The dkim group also contains DKIM_SIGNED; disable verification only.
                settings.put("symbols_disabled", List.of("DKIM_CHECK"));
            }
            if (!settings.isEmpty()) {
                requestBuilder.header("Settings", gson.toJson(settings));
            }

            Request request = requestBuilder.build();

            try (Response response = httpClient.newCall(request).execute()) {
                if (!response.isSuccessful()) {
                    throw new IOException("Rspamd scan failed: HTTP " + response.code());
                }

                String responseBody = response.body() != null ? response.body().string() : "";
                Map<String, Object> result = gson.fromJson(responseBody,
                        new TypeToken<Map<String, Object>>() {}.getType());
                if (result == null || !(result.get("score") instanceof Number score)
                        || !Double.isFinite(score.doubleValue()) || result.containsKey("error")) {
                    throw new IOException("Rspamd returned an invalid scan result");
                }
                this.lastScanResult = result;
                log.debug("Scan result: {}", result);
                return result;
            }
        } catch (IOException | JsonParseException e) {
            log.error("Rspamd scan failed: {}", e.getMessage());
            IOException failure = e instanceof IOException io ? io : new IOException("Invalid Rspamd JSON response", e);
            throw new UncheckedIOException("Rspamd scan failed", failure);
        }
    }

    /**
     * Check if content is detected as spam.
     *
     * @param content       The content to check (bytes).
     * @param spamThreshold The spam score threshold.
     * @return True if content is marked as spam, false otherwise.
     */
    public boolean isSpam(byte[] content, Double spamThreshold) {
        Map<String, Object> result = scanBytes(content);
        return isSpamResult(result, spamThreshold);
    }

    /**
     * Check if content is detected as spam.
     *
     * @param content The content to check (bytes).
     * @return True if content is marked as spam, false otherwise.
     */
    public boolean isSpam(byte[] content) {
        return isSpam(content, DEFAULT_SPAM_SCORE);
    }

    /**
     * Check if content is detected as spam.
     *
     * @param file          The file to check.
     * @param spamThreshold The spam score threshold.
     * @return True if content is marked as spam, false otherwise.
     * @throws IOException If the file cannot be read.
     */
    public boolean isSpam(File file, Double spamThreshold) throws IOException {
        Map<String, Object> result = scanFile(file);
        return isSpamResult(result, spamThreshold);
    }

    /**
     * Check if content is detected as spam.
     *
     * @param file The file to check.
     * @return True if content is marked as spam, false otherwise.
     * @throws IOException If the file cannot be read.
     */
    public boolean isSpam(File file) throws IOException {
        return isSpam(file, DEFAULT_SPAM_SCORE);
    }

    /**
     * Check if a scan result indicates spam.
     *
     * @param result        The scan result map.
     * @param spamThreshold The spam score threshold.
     * @return True if spam is detected, false otherwise.
     */
    private boolean isSpamResult(Map<String, Object> result, Double spamThreshold) {
        if (result == null || result.isEmpty()) {
            return false;
        }
        // If the "spam" key is present and true, consider it spam.
        if (result.get("spam") instanceof Boolean && (Boolean) result.get("spam") &&
                result.get("score") instanceof Double && (Double) result.get("score") >= spamThreshold) {
            log.info("Content marked as SPAM with score: {} above threshold: {}", result.get("score"), spamThreshold);
            return true;
        }

        return false;
    }

    /**
     * Get the spam score from the last scan result.
     *
     * @return The spam score or 0.0 if no scan has been performed.
     */
    public double getScore() {
        if (lastScanResult == null) {
            return 0.0;
        }
        Object score = lastScanResult.get("score");
        if (score instanceof Number) {
            return ((Number) score).doubleValue();
        }
        return 0.0;
    }

    /**
     * Get the detected symbols (rules that matched) from the last scan.
     *
     * @return Map of symbol names to their scores, or empty map if no scan performed.
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> getSymbols() {
        if (lastScanResult == null) {
            return Collections.emptyMap();
        }
        Object symbols = lastScanResult.get("symbols");
        if (symbols instanceof Map) {
            return (Map<String, Object>) symbols;
        }
        return Collections.emptyMap();
    }

    /**
     * Get the last complete scan result.
     *
     * @return Map representing the last scan result.
     */
    public Map<String, Object> getLastScanResult() {
        return lastScanResult != null ? lastScanResult : Collections.emptyMap();
    }

    /**
     * Set the email direction (inbound or outbound).
     *
     * @param direction The email direction.
     * @return Self.
     */
    public RspamdClient setEmailDirection(EmailDirection direction) {
        this.emailDirection = direction;
        log.debug("Email direction set to: {}", direction.toString());
        return this;
    }

    /**
     * Set whether SPF scanning is enabled.
     *
     * @param enabled True to enable SPF scanning.
     * @return Self.
     */
    public RspamdClient setSpfScanEnabled(boolean enabled) {
        this.spfScanEnabled = enabled;
        log.debug("SPF scan enabled: {}", enabled);
        return this;
    }

    /**
     * Set whether DKIM scanning is enabled.
     *
     * @param enabled True to enable DKIM scanning.
     * @return Self.
     */
    public RspamdClient setDkimScanEnabled(boolean enabled) {
        this.dkimScanEnabled = enabled;
        log.debug("DKIM scan enabled: {}", enabled);
        return this;
    }

    /**
     * Set whether DMARC scanning is enabled.
     *
     * @param enabled True to enable DMARC scanning.
     * @return Self.
     */
    public RspamdClient setDmarcScanEnabled(boolean enabled) {
        this.dmarcScanEnabled = enabled;
        log.debug("DMARC scan enabled: {}", enabled);
        return this;
    }

    /**
     * Sets the SMTP session context passed to Rspamd as standard /checkv2 headers.
     * These are required for SPF (Rspamd needs IP + Helo to check the sender's SPF record).
     *
     * @param senderIp       Connecting client IP address.
     * @param senderHelo     EHLO/HELO hostname.
     * @param senderHostname Reverse DNS hostname (PTR).
     * @param envelopeFrom   SMTP MAIL FROM address.
     * @param envelopeRcpt   SMTP RCPT TO address (first recipient).
     * @return Self.
     */
    public RspamdClient setSmtpContext(String senderIp, String senderHelo, String senderHostname,
                                       String envelopeFrom, String envelopeRcpt) {
        this.senderIp = senderIp;
        this.senderHelo = senderHelo;
        this.senderHostname = senderHostname;
        this.envelopeFrom = envelopeFrom;
        this.envelopeRecipients = envelopeRcpt == null || envelopeRcpt.isBlank() ? List.of() : List.of(envelopeRcpt);
        return this;
    }

    public RspamdClient setRecipients(List<String> recipients) {
        this.envelopeRecipients = List.copyOf(recipients);
        return this;
    }

    /**
     * The caller must supply only a successfully authenticated SMTP principal.
     */
    public RspamdClient setAuthenticatedUser(String user) {
        this.authenticatedUser = user;
        return this;
    }

    public RspamdClient setSettingsId(String settingsId) {
        this.settingsId = settingsId;
        return this;
    }

    /**
     * Requests Rspamd to produce a DKIM signature for the given email file.
     * <p>
     * Posts the raw email content to {@code /checkv2} with {@code PerformDkimSign: Yes},
     * {@code DkimDomain}, {@code DkimSelector}, and {@code DkimPrivateKey} headers.
     * The private key must be supplied as a base64 string without PEM header/footer lines.
     * <p>
     * Rspamd returns the computed {@code DKIM-Signature} header value in
     * {@code milter.add_headers.DKIM-Signature.value}. The caller is responsible for
     * prepending the resulting header to the email file before delivery.
     * <p>
     * Rspamd must have {@code use_http_headers = true} and {@code use_milter_headers = true}
     * set in its {@code dkim_signing} configuration for this to work.
     *
     * @param emailFile  File containing the raw email to sign.
     * @param domain     Signing domain (e.g., {@code "example.com"}).
     * @param selector   DKIM selector (e.g., {@code "default"}).
     * @param privateKey Base64-encoded private key content (no PEM headers/footers).
     * @return DKIM-Signature header value, or empty if signing failed.
     * @throws IOException If the email file cannot be read.
     */
    public Optional<String> sign(File emailFile, String domain, String selector, String privateKey) throws IOException {
        return sign(Files.readAllBytes(emailFile.toPath()), domain, selector, privateKey);
    }

    /**
     * Validates the file is readable before streaming it in a request body.
     *
     * @param file The file to validate.
     * @throws IOException If the file cannot be read.
     */
    private static void requireReadable(File file) throws IOException {
        if (!file.isFile() || !file.canRead()) {
            throw new IOException("File cannot be read: " + file.getPath());
        }
    }

    /**
     * Supplies Robin's generated envelope identifier, never the MIME Message-ID.
     *
     * @param value Stable identifier reused for scans of the same envelope.
     * @return This client.
     */
    public RspamdClient setQueueId(String value) {
        if (value == null || !value.matches("[A-Za-z0-9._:@-]{1,128}")) {
            throw new IllegalArgumentException("Invalid Rspamd queue identifier");
        }
        queueId = value;
        return this;
    }

    /**
     * Signs email content via Rspamd for the given domain and selector.
     * <p>Avoids re-reading the email from disk when signing with multiple domain/selector pairs.
     *
     * @param content    Raw email content to sign.
     * @param domain     Signing domain (e.g., {@code "example.com"}).
     * @param selector   DKIM selector (e.g., {@code "default"}).
     * @param privateKey Base64-encoded private key content (no PEM headers/footers).
     * @return DKIM-Signature header value, or empty if signing failed.
     */
    public Optional<String> sign(byte[] content, String domain, String selector, String privateKey) {
        RequestBody body = RequestBody.create(content, APPLICATION_OCTET_STREAM);
        Request request = new Request.Builder()
                .url(baseUrl + SCAN_ENDPOINT)
                .post(body)
                .addHeader("PerformDkimSign", "Yes")
                .addHeader("DkimDomain", domain)
                .addHeader("DkimSelector", selector)
                .addHeader("DkimPrivateKey", privateKey)
                .build();

        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                log.error("Rspamd DKIM sign request failed: HTTP {}", response.code());
                return Optional.empty();
            }
            String responseBody = response.body() != null ? response.body().string() : "{}";
            @SuppressWarnings("unchecked")
            Map<String, Object> result = gson.fromJson(responseBody, Map.class);
            return extractDkimSignature(result);
        } catch (Exception e) {
            log.error("DKIM sign request failed for domain {}: {}", domain, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Extracts the DKIM-Signature value from a Rspamd response map.
     *
     * @param result Rspamd JSON response deserialized as a Map.
     * @return DKIM-Signature header value, or empty if not present.
     */
    @SuppressWarnings("unchecked")
    private Optional<String> extractDkimSignature(Map<String, Object> result) {
        Object milter = result.get("milter");
        if (!(milter instanceof Map)) return Optional.empty();
        Object addHeaders = ((Map<String, Object>) milter).get("add_headers");
        if (!(addHeaders instanceof Map)) return Optional.empty();
        Object dkimEntry = ((Map<String, Object>) addHeaders).get("DKIM-Signature");
        if (!(dkimEntry instanceof Map)) return Optional.empty();
        Object value = ((Map<String, Object>) dkimEntry).get("value");
        if (!(value instanceof String)) return Optional.empty();
        return Optional.of((String) value);
    }
}
