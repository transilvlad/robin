package com.mimecast.robin.config;

import java.util.Map;
import java.util.List;

/**
 * Typed Dovecot-specific configuration extending BasicConfig.
 * <p>
 * Provides typed accessors for authentication backend (socket or SQL) and mailbox delivery backend.
 * The delivery backend is automatically selected based on which backend has `enabled: true`.
 * LMTP takes precedence if both are enabled. Shared delivery options and backend-specific
 * configuration are grouped logically under <code>saveLda</code> and <code>saveLmtp</code> objects.
 */
public class DovecotConfig extends BasicConfig {

    /**
     * Constructs DovecotConfig from a configuration map.
     *
     * @param map Configuration map containing Dovecot settings.
     */
    public DovecotConfig(Map<String, Object> map) {
        super(map);
    }

    /**
     * Checks if authentication is enabled.
     *
     * @return True if authentication is enabled, false otherwise.
     */
    public boolean isAuth() {
        return getBooleanProperty("auth", false);
    }

    /**
     * Checks if inbound recipient user lookup is enabled.
     * <p>
     * When false, RCPT TO recipients are accepted without checking if the user exists.
     * This does not affect SMTP AUTH on submission/SMTPS (controlled by authSql.enabled).
     *
     * @return True if user lookup validation is enabled, false to accept all recipients.
     */
    public boolean isUserLookup() {
        return getBooleanProperty("userLookup", true);
    }

    /**
     * Gets Dovecot authentication socket configuration.
     *
     * @return AuthSocket instance with client and userdb socket paths.
     */
    public AuthSocket getAuthSocket() {
        if (map.containsKey("authSocket") && map.get("authSocket") instanceof Map) {
            return new AuthSocket(getMapProperty("authSocket"));
        }
        // Fallback to legacy keys (not needed per request but useful for migration)
        return new AuthSocket(Map.of(
                "client", getStringProperty("authClientSocket", ""),
                "userdb", getStringProperty("authUserdbSocket", "")
        ));
    }

    /**
     * Gets mail proxy authentication configuration.
     *
     * @return ProxyAuth instance (disabled when not configured).
     */
    public ProxyAuth getProxyAuth() {
        if (map.containsKey("proxyAuth") && map.get("proxyAuth") instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> safeMap = (Map<String, Object>) map.get("proxyAuth");
            return new ProxyAuth(safeMap);
        }
        return new ProxyAuth(Map.of());
    }

    /**
     * Gets SQL authentication configuration properties.
     */
    public String getAuthSqlJdbcUrl() { return getStringProperty("authSql.jdbcUrl", ""); }

    /**
     * Gets SQL authentication username.
     *
     * @return SQL authentication username.
     */
    public String getAuthSqlUser() { return getStringProperty("authSql.user", ""); }

    /**
     * Gets SQL authentication password.
     *
     * @return SQL authentication password.
     */
    public String getAuthSqlPassword() { return getStringProperty("authSql.password", ""); }

    /**
     * Gets how long a SQL lookup waits for a pooled connection before it fails.
     *
     * @return Timeout in milliseconds between 250 and 60000 (default: 5000).
     */
    public long getAuthSqlConnectionTimeoutMillis() {
        return getLongProperty("authSql.connectionTimeoutMillis", 5000, 250, 60000);
    }

    /**
     * Gets how long a SQL lookup waits for the database to answer before it fails.
     *
     * @return Timeout in seconds between 0 and 600, 0 leaving the driver's default (default: 60).
     */
    public long getAuthSqlSocketTimeoutSeconds() {
        return getLongProperty("authSql.socketTimeoutSeconds", 60, 0, 600);
    }

    /**
     * Gets the most connections SQL lookups hold to the database at once.
     *
     * @return Pool size between 1 and 64 (default: 8).
     */
    public int getAuthSqlMaxPoolSize() {
        return Math.toIntExact(getLongProperty("authSql.maxPoolSize", 8, 1, 64));
    }

    /**
     * Gets SQL query to retrieve password hash for a user.
     *
     * @return SQL query string.
     */
    public String getAuthSqlPasswordQuery() { return getStringProperty("authSql.passwordQuery", ""); }

    /**
     * Gets SQL query to check if a user exists.
     *
     * @return SQL query string.
     */
    public String getAuthSqlUserQuery() { return getStringProperty("authSql.userQuery", ""); }

    /**
     * Gets SQL query to list all users.
     *
     * @return SQL query string.
     */
    public String getAuthSqlUsersQuery() {
        String usersQuery = getStringProperty("authSql.usersQuery", "");
        if (usersQuery != null && !usersQuery.isBlank()) {
            return usersQuery;
        }

        // Backward compatibility for older naming.
        String listQuery = getStringProperty("authSql.listQuery", "");
        if (listQuery != null && !listQuery.isBlank()) {
            return listQuery;
        }

        return "SELECT email FROM users ORDER BY email";
    }

    /**
     * Gets SQL query to check if a domain is served.
     *
     * @return SQL query string (empty means skip domain check).
     */
    public String getAuthSqlDomainQuery() { return getStringProperty("authSql.domainQuery", ""); }

    /**
     * Gets SQL query to resolve aliases to real destination addresses.
     *
     * @return SQL query string (empty means skip alias resolution).
     */
    public String getAuthSqlAliasQuery() { return getStringProperty("authSql.aliasQuery", ""); }

    /**
     * Gets LMTP backend configuration.
     *
     * @return SaveLmtp instance with LMTP settings.
     */
    public SaveLmtp getSaveLmtp() {
        if (map.containsKey("saveLmtp") && map.get("saveLmtp") instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> safeMap = (Map<String, Object>) map.get("saveLmtp");
            return new SaveLmtp(safeMap);
        }
        return new SaveLmtp(Map.of());
    }

    /**
     * Gets LDA backend configuration.
     *
     * @return SaveLda instance with LDA settings.
     */
    public SaveLda getSaveLda() {
        if (map.containsKey("saveLda") && map.get("saveLda") instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> safeMap = (Map<String, Object>) map.get("saveLda");
            return new SaveLda(safeMap);
        }
        return new SaveLda(Map.of());
    }

    /**
     * Gets maximum number of inline save attempts before giving up.
     * <p>
     * Applies to both LDA and LMTP backends.
     *
     * @return Maximum number of attempts (default: 2).
     */
    public long getInlineSaveMaxAttempts() { return getLongProperty("inlineSaveMaxAttempts", 2L); }

    /**
     * Gets delay (in seconds) between inline save retry attempts.
     * <p>
     * Applies to both LDA and LMTP backends.
     *
     * @return Delay in seconds (default: 3).
     */
    public long getInlineSaveRetryDelay() { return getLongProperty("inlineSaveRetryDelay", 3L); }

    /**
     * Gets behaviour on mailbox delivery failure.
     * <p>
     * Applies to both LDA and LMTP backends.
     *
     * @return Failure behaviour: "retry" or "bounce" (default: "retry").
     */
    public String getFailureBehaviour() { return getStringProperty("failureBehaviour", "retry"); }

    /**
     * Gets maximum retry count for mail queued for LDA delivery.
     *
     * @param defaultCount Retry count to use when none is configured.
     * @return Maximum retry count.
     */
    public int getMaxRetryCount(int defaultCount) {
        return Math.toIntExact(getLongProperty("maxRetryCount", (long) defaultCount));
    }

    /**
     * Checks if Dovecot socket authentication backend is enabled.
     *
     * @return True if authSocket.enabled is true, false otherwise.
     */
    public boolean isAuthSocketEnabled() {
        if (map.containsKey("authSocket") && map.get("authSocket") instanceof Map) {
            Object enabled = ((Map<?, ?>) map.get("authSocket")).get("enabled");
            return enabled instanceof Boolean && (Boolean) enabled;
        }
        return false;
    }

    /**
     * Validates the authSql settings its connection pool reads only when first used.
     * <p>The pool also serves sender authorization and the users API, so they are checked
     * whether or not SQL authentication is enabled.
     *
     * @throws IllegalArgumentException If a setting is out of bounds.
     */
    public void validate() {
        getAuthSqlConnectionTimeoutMillis();
        getAuthSqlSocketTimeoutSeconds();
        getAuthSqlMaxPoolSize();
    }

    /**
     * Checks if Dovecot SQL authentication backend is enabled.
     *
     * @return True if authSql.enabled is true, false otherwise.
     */
    public boolean isAuthSqlEnabled() {
        if (map.containsKey("authSql") && map.get("authSql") instanceof Map) {
            Object enabled = ((Map<?, ?>) map.get("authSql")).get("enabled");
            return enabled instanceof Boolean && (Boolean) enabled;
        }
        return false;
    }

    /**
     * Dovecot authentication socket configuration.
     * <p>
     * Holds paths to Dovecot authentication sockets for client (SASL mechanisms)
     * and userdb (user existence checks).
     */
    public static class AuthSocket {
        private final String client;
        private final String userdb;

        /**
         * Constructs AuthSocket from configuration map.
         *
         * @param map Configuration map containing client and userdb socket paths.
         */
        public AuthSocket(Map<String, Object> map) {
            this.client = map.getOrDefault("client", "").toString();
            this.userdb = map.getOrDefault("userdb", "").toString();
        }

        /**
         * Gets Dovecot authentication client socket path.
         *
         * @return Socket path for SASL mechanisms.
         */
        public String getClient() { return client; }

        /**
         * Gets Dovecot userdb lookup socket path.
         *
         * @return Socket path for user existence checks.
         */
        public String getUserdb() { return userdb; }
    }

    /**
     * LMTP backend configuration.
     * <p>
     * Holds configuration for LMTP-based mailbox delivery. LMTP is the default backend and recommended for
     * distributed and SQL-backed setups. It does not require Robin and Dovecot in the same container.
     */
    public static class SaveLmtp {
        private final boolean enabled;
        private final boolean inline;
        private final List<String> servers;
        private final int port;
        private final boolean tls;
        private final int connectionPoolSize;
        private final long connectionPoolTimeoutSeconds;
        private final long connectionIdleTimeoutSeconds;
        private final long connectionMaxLifetimeSeconds;
        private final int connectionMaxMessagesPerConnection;

        /**
         * Constructs SaveLmtp from configuration map.
         *
         * @param map Configuration map containing LMTP settings.
         */
        public SaveLmtp(Map<String, Object> map) {
            this.enabled = Boolean.TRUE.equals(map.getOrDefault("enabled", true));
            this.inline = !Boolean.FALSE.equals(map.getOrDefault("inline", true));
            @SuppressWarnings("unchecked")
            List<String> safeServers = (List<String>) map.getOrDefault("servers", List.of("127.0.0.1"));
            this.servers = safeServers;
            this.port = ((Number) map.getOrDefault("port", 24)).intValue();
            this.tls = Boolean.TRUE.equals(map.getOrDefault("tls", false));
            this.connectionPoolSize = ((Number) map.getOrDefault("connectionPoolSize", 50)).intValue();
            this.connectionPoolTimeoutSeconds = ((Number) map.getOrDefault("connectionPoolTimeoutSeconds", 60L)).longValue();
            this.connectionIdleTimeoutSeconds = ((Number) map.getOrDefault("connectionIdleTimeoutSeconds", 270L)).longValue();
            this.connectionMaxLifetimeSeconds = ((Number) map.getOrDefault("connectionMaxLifetimeSeconds", 1800L)).longValue();
            this.connectionMaxMessagesPerConnection = ((Number) map.getOrDefault("connectionMaxMessagesPerConnection", 100)).intValue();
        }

        /**
         * Gets enablement status of LMTP backend.
         *
         * @return True if enabled, false otherwise.
         */
        public boolean isEnabled() { return enabled; }

        /**
         * Gets whether SMTP accept should wait for LMTP completion.
         *
         * @return True to deliver inline, false to enqueue for async relay.
         */
        public boolean isInline() { return inline; }

        /**
         * Gets list of LMTP server addresses.
         *
         * @return List of server hostnames or IP addresses.
         */
        public List<String> getServers() { return servers; }

        /**
         * Gets LMTP server port.
         *
         * @return Port number (default: 24).
         */
        public int getPort() { return port; }

        /**
         * Gets TLS enablement for LMTP connections.
         *
         * @return True if TLS enabled, false otherwise.
         */
        public boolean isTls() { return tls; }

        /**
         * Gets maximum number of concurrent LMTP connections.
         * <p>
         * Limits concurrent deliveries to prevent overwhelming Dovecot.
         *
         * @return Connection pool size (default: 50).
         */
        public int getConnectionPoolSize() { return connectionPoolSize; }

        /**
         * Gets connection pool timeout in seconds.
         * <p>
         * Maximum time a thread will wait to acquire a connection permit.
         *
         * @return Timeout in seconds (default: 60).
         */
        public long getConnectionPoolTimeoutSeconds() { return connectionPoolTimeoutSeconds; }

        /**
         * Gets connection idle timeout in seconds.
         * <p>
         * Idle connections are closed after this time. Should be less than server-side timeout
         * (Dovecot LMTP default is 5 minutes / 300s) to allow for graceful QUIT before server closes.
         *
         * @return Idle timeout in seconds (default: 270, i.e., 4.5 minutes).
         */
        public long getConnectionIdleTimeoutSeconds() { return connectionIdleTimeoutSeconds; }

        /**
         * Gets connection maximum lifetime in seconds.
         * <p>
         * Connections are closed after this time regardless of activity.
         *
         * @return Max lifetime in seconds (default: 1800, i.e., 30 minutes).
         */
        public long getConnectionMaxLifetimeSeconds() { return connectionMaxLifetimeSeconds; }

        /**
         * Gets the maximum number of emails a pooled LMTP connection should carry before retirement.
         * <p>
         * This keeps long-lived connections hot for throughput while still rotating them before
         * server-side or network state becomes stale.
         *
         * @return Maximum envelopes per connection (default: 100).
         */
        public int getConnectionMaxMessagesPerConnection() { return connectionMaxMessagesPerConnection; }
    }

    /**
     * LDA backend configuration.
     * <p>
     * Holds configuration for LDA-based mailbox delivery. LDA requires Robin and Dovecot in the same container
     * or host, and uses UNIX sockets and the LDA binary for delivery.
     */
    public static class SaveLda {

        private final boolean enabled;
        private final boolean inline;
        private final String ldaBinary;
        private final String inboxFolder;
        private final String sentFolder;
        private final int maxConcurrency;
        private final long ldaTimeoutSeconds;

        /**
         * Constructs SaveLda from configuration map.
         *
         * @param map Configuration map containing LDA settings.
         */
        public SaveLda(Map<String, Object> map) {
            this.enabled = Boolean.TRUE.equals(map.getOrDefault("enabled", false));
            this.inline = !Boolean.FALSE.equals(map.getOrDefault("inline", true));
            this.ldaBinary = map.getOrDefault("ldaBinary", "/usr/libexec/dovecot/dovecot-lda").toString();
            this.inboxFolder = map.getOrDefault("inboxFolder", "INBOX").toString();
            this.sentFolder = map.getOrDefault("sentFolder", "Sent").toString();
            this.maxConcurrency = ((Number) map.getOrDefault("maxConcurrency", 50)).intValue();
            this.ldaTimeoutSeconds = ((Number) map.getOrDefault("ldaTimeoutSeconds", 30L)).longValue();
        }

        /**
         * Gets enablement status of LDA backend.
         *
         * @return True if enabled, false otherwise.
         */
        public boolean isEnabled() { return enabled; }

        /**
         * Gets whether SMTP accept should wait for LDA completion.
         *
         * @return True to deliver inline, false to enqueue for async relay.
         */
        public boolean isInline() { return inline; }

        /**
         * Gets path to Dovecot LDA binary.
         *
         * @return LDA binary path.
         */
        public String getLdaBinary() { return ldaBinary; }

        /**
         * Gets folder for inbound email delivery via LDA.
         *
         * @return Folder name (default: "INBOX").
         */
        public String getInboxFolder() { return inboxFolder; }

        /**
         * Gets folder for outbound email delivery via LDA.
         *
         * @return Folder name (default: "Sent").
         */
        public String getSentFolder() { return sentFolder; }

        /**
         * Gets maximum concurrent LDA subprocess limit.
         *
         * @return Maximum concurrent LDA processes (default: 50).
         */
        public int getMaxConcurrency() { return maxConcurrency; }

        /**
         * Gets timeout in seconds for LDA subprocess execution.
         * <p>
         * LDA processes are killed if they exceed this timeout.
         *
         * @return Timeout in seconds (default: 30).
         */
        public long getLdaTimeoutSeconds() { return ldaTimeoutSeconds; }
    }

    /**
     * Mail proxy authentication configuration.
     * <p>
     * Backs the API endpoint used by an nginx mail proxy (auth_http) in front of an IMAP/POP3 server
     * that does not resolve aliases itself. Each backend is a host:port pair. Hosts are resolved to an
     * IP address per request because nginx only accepts IP addresses in its Auth-Server header.
     */
    public static class ProxyAuth {
        private final boolean enabled;
        private final String imap;
        private final String pop3;
        private final long failureWait;

        /**
         * Constructs ProxyAuth from configuration map.
         *
         * @param map Configuration map containing proxy authentication settings.
         */
        public ProxyAuth(Map<String, Object> map) {
            this.enabled = Boolean.TRUE.equals(map.getOrDefault("enabled", false));
            this.imap = String.valueOf(map.getOrDefault("imap", ""));
            this.pop3 = String.valueOf(map.getOrDefault("pop3", ""));
            this.failureWait = ((Number) map.getOrDefault("failureWait", 3L)).longValue();
        }

        /**
         * Gets enablement status of the proxy authentication endpoint.
         *
         * @return True if enabled, false otherwise.
         */
        public boolean isEnabled() { return enabled; }

        /**
         * Gets the IMAP backend as host:port.
         *
         * @return IMAP backend (empty when not configured).
         */
        public String getImap() { return imap; }

        /**
         * Gets the POP3 backend as host:port.
         *
         * @return POP3 backend (empty when not configured).
         */
        public String getPop3() { return pop3; }

        /**
         * Gets seconds the proxy waits before answering a failed login.
         *
         * @return Wait in seconds (default: 3).
         */
        public long getFailureWait() { return failureWait; }
    }
}
