package com.mimecast.robin.config.server;

import com.mimecast.robin.config.ConfigFoundation;
import okhttp3.HttpUrl;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * Rspamd configuration.
 *
 * <p>This class provides type safe access to Rspamd spam filtering configuration.
 *
 * @see com.mimecast.robin.scanners.RspamdClient
 */
public class RspamdConfig extends ConfigFoundation {

    /**
     * Constructs a new RspamdConfig instance.
     *
     * @param map Configuration map.
     */
    public RspamdConfig(Map<String, Object> map) {
        super(map);
    }

    /**
     * Checks if Rspamd integration is enabled.
     *
     * @return true if enabled, false otherwise.
     */
    public boolean isEnabled() {
        return getBooleanProperty("enabled", false);
    }

    /**
     * Gets Rspamd server host.
     *
     * @return Rspamd server hostname or IP address.
     */
    public String getHost() {
        return getStringProperty("host", "localhost");
    }

    /**
     * Gets Rspamd server port.
     *
     * @return Rspamd server port number.
     */
    public int getPort() {
        return Math.toIntExact(getLongProperty("port", 11333L));
    }

    /**
     * Gets connection timeout in seconds.
     *
     * @return Timeout in seconds.
     */
    public int getTimeout() {
        return Math.toIntExact(getLongProperty("timeout", 30L));
    }

    /**
     * Gets the SMTP action to take when Rspamd cannot complete a scan.
     *
     * @return {@code continue}, {@code defer} or {@code reject}; defaults to {@code defer}.
     */
    public String getOnFailure() {
        String action = getStringProperty("onFailure", "defer");
        return switch (action) {
            case "continue", "defer", "reject" -> action;
            default -> throw new IllegalArgumentException("Rspamd onFailure must be continue, defer or reject");
        };
    }

    /**
     * Gets the action applied to Rspamd spam verdicts.
     * <p>{@code enforce} applies Rspamd actions and thresholds; {@code tag} accepts spam verdicts and
     * leaves them in Robin's trace headers and scan results. Scanner failures and required signing
     * still follow their configured policies.
     *
     * @return {@code enforce} or {@code tag}; defaults to {@code enforce}.
     */
    public String getOnSpam() {
        String action = getStringProperty("onSpam", "enforce");
        return switch (action) {
            case "enforce", "tag" -> action;
            default -> throw new IllegalArgumentException("Rspamd onSpam must be enforce or tag");
        };
    }

    /**
     * Checks if SPF scanning is enabled.
     *
     * @return true if SPF scanning is enabled, false otherwise.
     */
    public boolean isSpfScanEnabled() {
        return getBooleanProperty("spfScanEnabled", true);
    }

    /**
     * Checks if DKIM scanning is enabled.
     *
     * @return true if DKIM scanning is enabled, false otherwise.
     */
    public boolean isDkimScanEnabled() {
        return getBooleanProperty("dkimScanEnabled", true);
    }

    /**
     * Checks if DMARC scanning is enabled.
     *
     * @return true if DMARC scanning is enabled, false otherwise.
     */
    public boolean isDmarcScanEnabled() {
        return getBooleanProperty("dmarcScanEnabled", true);
    }

    /**
     * Gets spam score threshold for rejecting emails.
     * <p>
     * Emails with score >= rejectThreshold will be rejected with a 5xx error.
     *
     * @return Rejection threshold score.
     */
    public double getRejectThreshold() {
        return getDoubleProperty("rejectThreshold", 7.0);
    }

    /**
     * Gets spam score threshold for discarding emails.
     * <p>
     * Emails with score >= discardThreshold will be silently discarded.
     *
     * @return Discard threshold score.
     */
    public double getDiscardThreshold() {
        return getDoubleProperty("discardThreshold", 15.0);
    }

    /**
     * Whether high-scoring spam is accepted and discarded instead of rejected.
     *
     * @return True by default for compatibility with threshold-based handling.
     */
    public boolean isDiscardEnabled() {
        return getBooleanProperty("discardEnabled", true);
    }

    public boolean isDkimSigningRequired() {
        return getBooleanProperty("requireDkimSigning", false);
    }

    public String getInboundSettingsId() {
        return getStringProperty("inboundSettingsId", "");
    }

    public String getOutboundSettingsId() {
        return getStringProperty("outboundSettingsId", "");
    }

    /**
     * Gets DKIM signing configuration.
     *
     * @return DkimSigningConfig instance.
     */
    public DkimSigningConfig getDkimSigning() {
        if (map.containsKey("dkimSigning") && map.get("dkimSigning") instanceof Map) {
            return new DkimSigningConfig(getMapProperty("dkimSigning"));
        }
        return new DkimSigningConfig(new HashMap<>());
    }

    /**
     * DKIM signing SQL lookup configuration.
     * <p>
     * Configures the database used to query signing domain and selector pairs for outbound emails.
     * The signing query must return {@code domain} and {@code selector} columns, and may return
     * multiple rows to apply more than one DKIM signature per message.
     */
    public static class DkimSigningConfig extends ConfigFoundation {

        /**
         * Key source of the signing query and key files.
         */
        public static final String KEY_SOURCE_FILE = "file";

        /**
         * Key source of Robin Admin's signing key API.
         */
        public static final String KEY_SOURCE_ROBIN_ADMIN = "robin-admin";

        /**
         * Key path template used when {@code keyPath} is not set.
         */
        public static final String DEFAULT_KEY_PATH = "/usr/local/robin/cfg/dkim/$domain.$selector.key";

        /**
         * Constructs a new DkimSigningConfig instance.
         *
         * @param map Configuration map.
         */
        public DkimSigningConfig(Map<String, Object> map) {
            super(map);
        }

        /**
         * Checks if DKIM signing lookup is enabled.
         *
         * @return True if enabled, false otherwise.
         */
        public boolean isEnabled() {
            return getBooleanProperty("enabled", false);
        }

        /**
         * Validates the settings the signing lookup pool and the key source read only when first used.
         *
         * @throws IllegalArgumentException If DKIM signing is enabled and a setting is missing or out of bounds.
         */
        public void validate() {
            if (!isEnabled()) return;
            getMaxPoolSize();
            getConnectionTimeoutMillis();
            getSocketTimeoutSeconds();
            if (KEY_SOURCE_ROBIN_ADMIN.equals(getKeySource())) {
                getRobinAdmin().validate();
            } else if (getKeyPath().isBlank()) {
                throw new IllegalArgumentException("dkimSigning keyPath must be set");
            }
        }

        /**
         * Gets where signing selectors and keys come from.
         * <ul>
         *   <li>{@code "file"} (default): {@link #getSigningQuery()} against {@link #getJdbcUrl()} for the
         *       selectors, and {@link #getKeyPath()} for the keys</li>
         *   <li>{@code "robin-admin"}: Robin Admin's signing key API, see {@link #getRobinAdmin()}; no query
         *       is run and no key file read</li>
         * </ul>
         *
         * @return {@code file} or {@code robin-admin}.
         * @throws IllegalArgumentException If another value is set.
         */
        public String getKeySource() {
            String source = getStringProperty("keySource", KEY_SOURCE_FILE);
            if (!KEY_SOURCE_FILE.equals(source) && !KEY_SOURCE_ROBIN_ADMIN.equals(source)) {
                throw new IllegalArgumentException("dkimSigning keySource must be file or robin-admin");
            }
            return source;
        }

        /**
         * Gets the Robin Admin signing key API settings, used when {@link #getKeySource()} is {@code robin-admin}.
         *
         * @return RobinAdminKeySourceConfig instance.
         */
        public RobinAdminKeySourceConfig getRobinAdmin() {
            if (map.get("robinAdmin") instanceof Map) {
                return new RobinAdminKeySourceConfig(getMapProperty("robinAdmin"));
            }
            return new RobinAdminKeySourceConfig(new HashMap<>());
        }

        /**
         * Gets the JDBC URL for the DKIM signing database.
         *
         * @return JDBC URL string.
         */
        public String getJdbcUrl() {
            return getStringProperty("jdbcUrl", "");
        }

        /**
         * Gets the database username.
         *
         * @return Database username.
         */
        public String getUser() {
            return getStringProperty("user", "");
        }

        /**
         * Gets the database password.
         *
         * @return Database password.
         */
        public String getPassword() {
            return getStringProperty("password", "");
        }

        /**
         * Gets the most connections signing lookups hold to the database at once.
         *
         * @return Pool size between 1 and 16 (default: 4).
         */
        public int getMaxPoolSize() {
            int size = Math.toIntExact(getLongProperty("maxPoolSize", 4L));
            if (size < 1 || size > 16) {
                throw new IllegalArgumentException("dkimSigning maxPoolSize must be between 1 and 16");
            }
            return size;
        }

        /**
         * Gets how long a signing lookup waits for a database connection before it fails.
         *
         * @return Timeout in milliseconds between 250 and 60000 (default: 5000).
         */
        public long getConnectionTimeoutMillis() {
            long timeout = getLongProperty("connectionTimeoutMillis", 5000L);
            if (timeout < 250 || timeout > 60000) {
                throw new IllegalArgumentException("dkimSigning connectionTimeoutMillis must be between 250 and 60000");
            }
            return timeout;
        }

        /**
         * Gets how long a signing lookup waits for the database to answer before it fails.
         *
         * @return Timeout in seconds between 0 and 600, 0 leaving the driver's default (default: 10).
         */
        public int getSocketTimeoutSeconds() {
            long timeout = getLongProperty("socketTimeoutSeconds", 10L);
            if (timeout < 0 || timeout > 600) {
                throw new IllegalArgumentException("dkimSigning socketTimeoutSeconds must be between 0 and 600");
            }
            return (int) timeout;
        }

        /**
         * Gets the SQL query used to look up signing domain and selector pairs.
         * <p>
         * The query receives the sender domain as its only parameter ({@code ?}) and must return
         * rows with {@code domain} and {@code selector} columns. Multiple rows are supported.
         *
         * @return SQL query string.
         */
        public String getSigningQuery() {
            return getStringProperty("signingQuery", "");
        }

        /**
         * Gets the filesystem path template for DKIM private key files.
         * <p>
         * The template may contain {@code $domain} and {@code $selector} placeholders which are
         * replaced at runtime. The resolved path must be readable by the Robin process.
         * The key file must be a PEM private key, PKCS8 (or PKCS1 RSA with the Rspamd backend).
         * <p>
         * Defaults to {@value #DEFAULT_KEY_PATH}, inside Robin's configuration directory, where Robin
         * Admin's fleet agent delivers keys.
         *
         * @return Key path template string, or empty string if set empty.
         */
        public String getKeyPath() {
            return getStringProperty("keyPath", DEFAULT_KEY_PATH);
        }

        /**
         * Gets the DKIM signing backend to use.
         * <p>
         * Supported values:
         * <ul>
         *   <li>{@code "rspamd"} (default) — delegates to Rspamd via HTTP</li>
         *   <li>{@code "native"} — signs locally using Apache jDKIM, no external service</li>
         * </ul>
         * A plugin override registered via {@code Factories.setDkimSigner()} takes precedence
         * over this setting.
         *
         * @return Backend identifier string.
         */
        public String getBackend() {
            return getStringProperty("backend", "rspamd");
        }
    }

    /**
     * Robin Admin signing key API settings of DKIM signing.
     * <p>
     * Robin asks {@code GET {url}/api/dkim/signing-key?domain=<sender domain>} with the API key in
     * {@code apiKeyFile} as a bearer token, and signs with the selector and key it answers with.
     */
    public static class RobinAdminKeySourceConfig extends ConfigFoundation {

        /**
         * Constructs a new RobinAdminKeySourceConfig instance.
         *
         * @param map Configuration map.
         */
        public RobinAdminKeySourceConfig(Map<String, Object> map) {
            super(map);
        }

        /**
         * Validates the settings, so a bad value fails startup or a reload instead of the signing that reads them.
         *
         * @throws IllegalArgumentException If a setting is missing, out of bounds, or its API key file cannot be read.
         */
        public void validate() {
            // Parsed as the HTTP client parses it, which takes http and https URLs only.
            HttpUrl url = HttpUrl.parse(getUrl().strip());
            if (url == null || url.query() != null || url.fragment() != null) {
                throw new IllegalArgumentException(
                        "dkimSigning robinAdmin.url must be an http or https URL without a query");
            }

            String apiKeyFile = getApiKeyFile();
            if (apiKeyFile.isBlank()) {
                throw new IllegalArgumentException("dkimSigning robinAdmin.apiKeyFile must be set");
            }
            try {
                readApiKey(apiKeyFile);
            } catch (IOException e) {
                throw new IllegalArgumentException("dkimSigning robinAdmin." + e.getMessage());
            }

            getTimeoutMillis();
            getCacheSeconds();
            getStaleSeconds();
        }

        /**
         * Reads Robin's API key for Robin Admin, at config load and for every request, so a replaced file is used at once.
         *
         * @param apiKeyFile Path of the file holding the key.
         * @return The key, without surrounding white space.
         * @throws IOException If the file cannot be read or holds no key; the message names the file, never the key.
         */
        public static String readApiKey(String apiKeyFile) throws IOException {
            String apiKey;
            try {
                apiKey = Files.readString(Path.of(apiKeyFile)).trim();
            } catch (IOException | InvalidPathException e) {
                throw new IOException("apiKeyFile cannot be read: " + apiKeyFile, e);
            }
            if (apiKey.isEmpty()) {
                throw new IOException("apiKeyFile is empty: " + apiKeyFile);
            }
            return apiKey;
        }

        /**
         * Gets Robin Admin's base URL, which {@code /api/dkim/signing-key} is appended to.
         *
         * @return URL, or empty string if not configured.
         */
        public String getUrl() {
            return getStringProperty("url", "");
        }

        /**
         * Gets the path of the file holding Robin's API key for Robin Admin, read for every request.
         *
         * @return File path, or empty string if not configured.
         */
        public String getApiKeyFile() {
            return getStringProperty("apiKeyFile", "");
        }

        /**
         * Gets how long a request to Robin Admin may take before it fails and defers the message.
         *
         * @return Timeout in milliseconds between 250 and 60000 (default: 5000).
         */
        public long getTimeoutMillis() {
            long timeout = getLongProperty("timeoutMillis", 5000L);
            if (timeout < 250 || timeout > 60000) {
                throw new IllegalArgumentException("dkimSigning robinAdmin.timeoutMillis must be between 250 and 60000");
            }
            return timeout;
        }

        /**
         * Gets how long Robin Admin's answer for a domain is kept in memory, a domain without a key too.
         *
         * @return Seconds between 0 and 3600, 0 asking for every message (default: 60).
         */
        public int getCacheSeconds() {
            long seconds = getLongProperty("cacheSeconds", 60L);
            if (seconds < 0 || seconds > 3600) {
                throw new IllegalArgumentException("dkimSigning robinAdmin.cacheSeconds must be between 0 and 3600");
            }
            return (int) seconds;
        }

        /**
         * Gets how old Robin Admin's last answer for a domain may be and still be used while Robin Admin fails,
         * so an outage does not hold the mail of every sender domain.
         *
         * @return Seconds between 0 and 604800, 0 deferring the message whenever Robin Admin fails (default: 86400).
         */
        public int getStaleSeconds() {
            long seconds = getLongProperty("staleSeconds", 86400L);
            if (seconds < 0 || seconds > 604800) {
                throw new IllegalArgumentException("dkimSigning robinAdmin.staleSeconds must be between 0 and 604800");
            }
            return (int) seconds;
        }
    }
}
