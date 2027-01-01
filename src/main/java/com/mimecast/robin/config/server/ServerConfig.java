package com.mimecast.robin.config.server;

import com.google.gson.Gson;
import com.mimecast.robin.config.BasicConfig;
import com.mimecast.robin.config.DovecotConfig;
import com.mimecast.robin.config.S3Config;
import com.mimecast.robin.config.StalwartConfig;
import com.mimecast.robin.config.ConfigFoundation;
import com.mimecast.robin.config.SecretReferences;
import com.mimecast.robin.smtp.session.Session;
import com.mimecast.robin.util.Magic;
import com.mimecast.robin.util.PathUtils;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Server configuration.
 *
 * <p>This class provides type safe access to server configuration.
 * <p>It also maps authentication users and behaviour scenarios to corresponding objects.
 *
 * @see UserConfig
 * @see ScenarioConfig
 */
@SuppressWarnings("unchecked")
public class ServerConfig extends ConfigFoundation {

    /**
     * Configuration directory.
     */
    private String configDir;
    // Name of the server file, for errors in its inline sections.
    private String fileName = "server.json5";

    /**
     * Mapping of configuration keys to their filenames for lazy loading.
     */
    private static final Map<String, String> CONFIG_FILENAMES = new HashMap<>();

    /**
     * Keys that have already been resolved from external files, including missing files.
     */
    private final Set<String> resolvedExternalConfigs = ConcurrentHashMap.newKeySet();

    /**
     * Serializes the first resolution attempt for each external config key.
     */
    private final Object externalConfigLoadLock = new Object();

    /**
     * Parsed scanner configuration, reused while the underlying scanners map is the same instance.
     */
    private record ScannerSnapshot(Map<?, ?> source, ScannerConfig config) {
    }

    private volatile ScannerSnapshot scannerSnapshot;

    static {
        CONFIG_FILENAMES.put("webhooks", "webhooks.json5");
        CONFIG_FILENAMES.put("storage", "storage.json5");
        CONFIG_FILENAMES.put("queue", "queue.json5");
        CONFIG_FILENAMES.put("relay", "relay.json5");
        CONFIG_FILENAMES.put("dovecot", "dovecot.json5");
        CONFIG_FILENAMES.put("stalwart", "stalwart.json5");
        CONFIG_FILENAMES.put("s3", "s3.json5");
        CONFIG_FILENAMES.put("prometheus", "prometheus.json5");
        CONFIG_FILENAMES.put("users", "users.json5");
        CONFIG_FILENAMES.put("scenarios", "scenarios.json5");
        CONFIG_FILENAMES.put("vault", "vault.json5");
        CONFIG_FILENAMES.put("clamav", "clamav.json5");
        CONFIG_FILENAMES.put("rspamd", "rspamd.json5");
        CONFIG_FILENAMES.put("scanners", "scanners.json5");
        CONFIG_FILENAMES.put("blocklist", "blocklist.json5");
        CONFIG_FILENAMES.put("whitelist", "whitelist.json5");
        CONFIG_FILENAMES.put("geoip", "geoip.json5");
        CONFIG_FILENAMES.put("distributedRate", "distributed-rate.json5");
        CONFIG_FILENAMES.put("blackhole", "blackhole.json5");
        CONFIG_FILENAMES.put("proxy", "proxy.json5");
        CONFIG_FILENAMES.put("bots", "bots.json5");
    }

    /**
     * Constructs a new ServerConfig instance.
     */
    public ServerConfig() {
        super();
        this.configDir = null;
    }

    /**
     * Constructs a new ServerConfig instance.
     *
     * @param map Configuration map.
     */
    public ServerConfig(Map<String, Object> map) {
        super(map);
    }

    /**
     * Constructs a new ServerConfig instance with configuration path.
     *
     * @param path Path to configuration file.
     * @throws IOException Unable to read file.
     */
    public ServerConfig(String path) throws IOException {
        super(path);
        this.configDir = new File(path).getParent();
        this.fileName = new File(path).getName();
    }

    /**
     * Gets hostname.
     *
     * @return Hostname.
     */
    public String getHostname() {
        return getStringProperty("hostname", "example.com");
    }

    /**
     * Gets bind address.
     *
     * @return Bind address string.
     */
    public String getBind() {
        return getStringProperty("bind", "::");
    }

    /**
     * Gets SMTP port.
     *
     * @return Bind address number.
     */
    public int getSmtpPort() {
        return Math.toIntExact(getLongProperty("smtpPort", 25L));
    }

    /**
     * Gets SMTPS port.
     *
     * @return Bind address number.
     */
    public int getSecurePort() {
        return Math.toIntExact(getLongProperty("securePort", 465L));
    }

    /**
     * Gets Submission port.
     *
     * @return Bind address number.
     */
    public int getSubmissionPort() {
        return Math.toIntExact(getLongProperty("submissionPort", 587L));
    }

    /**
     * Gets SMTP port listener configuration.
     *
     * @return ListenerConfig instance.
     */
    public ListenerConfig getSmtpConfig() {
        return new ListenerConfig(getMapProperty("smtpConfig"));
    }

    /**
     * Gets secure port listener configuration.
     *
     * @return ListenerConfig instance.
     */
    public ListenerConfig getSecureConfig() {
        return new ListenerConfig(getMapProperty("secureConfig"));
    }

    /**
     * Gets submission port listener configuration.
     *
     * @return ListenerConfig instance.
     */
    public ListenerConfig getSubmissionConfig() {
        return new ListenerConfig(getMapProperty("submissionConfig"));
    }

    /**
     * Gets how long SMTP sessions open at shutdown have to finish before they are closed.
     *
     * @return Seconds, at least 0 (default: 10).
     */
    public int getSmtpShutdownGraceSeconds() {
        return Math.toIntExact(Math.max(0L, getLongProperty("smtpShutdownGraceSeconds", 10L)));
    }

    /**
     * Gets the IPv6 prefix length used to group clients for per-IP DoS limits.
     * <p>IPv6 clients in the same prefix share connection limits and rate windows.
     * Each address counts on its own by default, since large senders run many relays
     * in one /64; a shorter prefix such as 64 stops a client rotating addresses.
     *
     * @return Prefix length, 1 to 128 (default: 128).
     * @throws IllegalArgumentException If it is not a prefix length of an IPv6 address.
     */
    public int getIpv6PrefixLength() {
        return (int) getLongProperty("ipv6PrefixLength", 128L, 1, 128);
    }

    /**
     * Gets DNS negative TTL (seconds) for caching NXDOMAIN/NODATA responses.
     *
     * @return ttl seconds.
     */
    public int getDnsNegativeTtl() {
        return Math.toIntExact(getLongProperty("dnsNegativeTtl", 300L));
    }

    /**
     * Gets DNS resolver configuration.
     *
     * @return DnsConfig instance.
     */
    public DnsConfig getDnsConfig() {
        if (map.containsKey("dns")) {
            return new DnsConfig(getMapProperty("dns"));
        }
        return new DnsConfig(null);
    }

    /**
     * Is AUTH enabled.
     *
     * @return Boolean.
     */
    public boolean isAuth() {
        return getBooleanProperty("auth", false);
    }

    /**
     * Is STARTTLS enabled.
     *
     * @return Boolean.
     */
    public boolean isStartTls() {
        return getBooleanProperty("starttls", true);
    }

    /**
     * Is CHUNKING enabled.
     *
     * @return Boolean.
     */
    public boolean isChunking() {
        return getBooleanProperty("chunking", true);
    }

    /**
     * Whether Robin prepends its Authentication-Results header to inbound mail.
     * <p>Config: {@code traceHeaders.authenticationResults}, default true. Turn it off where stored
     * messages must stay as they arrived, such as journal archiving.
     *
     * @return Boolean.
     */
    public boolean isAuthenticationResultsHeader() {
        return new BasicConfig(getMapProperty("traceHeaders")).getBooleanProperty("authenticationResults", true);
    }

    /**
     * Whether Robin prepends X-Spam-Status, X-Spam-Score and X-Spam-Flag to scanned mail.
     * <p>Config: {@code traceHeaders.spam}, default true.
     *
     * @return Boolean.
     */
    public boolean isSpamHeaders() {
        return new BasicConfig(getMapProperty("traceHeaders")).getBooleanProperty("spam", true);
    }

    /**
     * Gets key store.
     *
     * @return Key store path.
     */
    public String getKeyStore() {
        return getStringProperty("keystore", "/usr/local/keystore.jks");
    }

    /**
     * Gets key store password.
     *
     * @return Key store password string or path.
     */
    public String getKeyStorePassword() {
        return getStringProperty("keystorepassword", "");
    }

    /**
     * Gets PEM certificate file path.
     *
     * @return PEM certificate path, or empty string if not configured.
     */
    public String getPemCertPath() {
        return getStringProperty("pemCert", "");
    }

    /**
     * Gets PEM private key file path.
     *
     * @return PEM private key path, or empty string if not configured.
     */
    public String getPemKeyPath() {
        return getStringProperty("pemKey", "");
    }

    /**
     * Gets trust store.
     *
     * @return Trust store path.
     */
    public String getTrustStore() {
        return getStringProperty("truststore", "/usr/local/truststore.jks");
    }

    /**
     * Gets trust store password.
     *
     * @return Trust store password string or path.
     */
    public String getTrustStorePassword() {
        return getStringProperty("truststorepassword", "");
    }

    /**
     * Allows accepting self-signed certificates when true.
     * ONLY enable for local testing; never in production.
     *
     * @return Boolean (default: false).
     */
    public boolean isAllowSelfSigned() {
        return getBooleanProperty("allowSelfSigned", false);
    }

    /**
     * Gets service endpoint configuration.
     *
     * @return EndpointConfig instance for service.
     */
    public EndpointConfig getService() {
        return getEndpointConfig("service");
    }

    /**
     * Gets API endpoint configuration.
     *
     * @return EndpointConfig instance for API.
     */
    public EndpointConfig getApi() {
        return getEndpointConfig("api");
    }

    /**
     * Gets endpoint configuration with magic replacement applied.
     *
     * @param key         Configuration key (service or api).
     * @return EndpointConfig instance.
     */
    private EndpointConfig getEndpointConfig(String key) {
        if (map.containsKey(key) && map.get(key) instanceof Map) {
            Map<String, Object> endpointMap = getMapProperty(key);
            Map<String, Object> processedMap = applyMagicToConfig(endpointMap);
            return new EndpointConfig(processedMap);
        }
        return new EndpointConfig(new HashMap<>());
    }

    /**
     * Gets Vault configuration.
     *
     * @return VaultConfig instance.
     */
    public VaultConfig getVault() {
        loadExternalIfAbsent("vault", Map.class);

        if (map.containsKey("vault")) {
            return new VaultConfig(getMapProperty("vault"));
        }
        return new VaultConfig(new HashMap<>());
    }

    /**
     * Gets RBL (Realtime Blackhole List) configuration.
     *
     * @return RblConfig instance.
     */
    public RblConfig getRblConfig() {
        if (map.containsKey("rbl")) {
            return new RblConfig(getMapProperty("rbl"));
        }
        // Return default config if not defined.
        return new RblConfig(null);
    }

    /**
     * Gets GeoIP configuration.
     *
     * @return GeoIpConfig instance.
     */
    public GeoIpConfig getGeoIpConfig() {
        loadExternalIfAbsent("geoip", Map.class);

        if (map.containsKey("geoip")) {
            return new GeoIpConfig(getMapProperty("geoip"));
        }
        // Return default config if not defined.
        return new GeoIpConfig(null);
    }

    /**
     * Gets distributed rate limiting configuration.
     *
     * @return DistributedRateConfig instance.
     */
    public DistributedRateConfig getDistributedRateConfig() {
        loadExternalIfAbsent("distributedRate", Map.class);

        if (map.containsKey("distributedRate")) {
            return new DistributedRateConfig(getMapProperty("distributedRate"));
        }
        return new DistributedRateConfig(null);
    }

    /**
     * Gets adaptive rate limiting configuration.
     * <p>This configuration lives inline inside {@code server.json5} under the {@code adaptiveRate} key.
     *
     * @return AdaptiveRateConfig instance.
     */
    public AdaptiveRateConfig getAdaptiveRateConfig() {
        if (map.containsKey("adaptiveRate")) {
            return new AdaptiveRateConfig(getMapProperty("adaptiveRate"));
        }
        return new AdaptiveRateConfig(null);
    }

    /**
     * Gets whitelist configuration.
     *
     * @return WhitelistConfig instance.
     */
    public WhitelistConfig getWhitelistConfig() {
        loadExternalIfAbsent("whitelist", Map.class);

        if (map.containsKey("whitelist")) {
            return new WhitelistConfig(getMapProperty("whitelist"));
        }
        // Return default config if not defined.
        return new WhitelistConfig(null);
    }

    /**
     * Gets blocklist configuration.
     *
     * @return BlocklistConfig instance.
     */
    public BlocklistConfig getBlocklistConfig() {
        loadExternalIfAbsent("blocklist", Map.class);

        if (map.containsKey("blocklist")) {
            return new BlocklistConfig(getMapProperty("blocklist"));
        }
        // Return default config if not defined.
        return new BlocklistConfig(null);
    }

    /**
     * Gets blackhole configuration.
     *
     * @return BlackholeConfig instance.
     */
    public BlackholeConfig getBlackholeConfig() {
        loadExternalIfAbsent("blackhole", Map.class);

        if (map.containsKey("blackhole")) {
            return new BlackholeConfig(getMapProperty("blackhole"));
        }
        // Return default config if not defined.
        return new BlackholeConfig(null);
    }

    /**
     * Gets proxy configuration.
     *
     * @return ProxyConfig instance.
     */
    public ProxyConfig getProxy() {
        loadExternalIfAbsent("proxy", Map.class);

        if (map.containsKey("proxy")) {
            return new ProxyConfig(getMapProperty("proxy"));
        }
        // Return default config if not defined.
        return new ProxyConfig(null);
    }

    /**
     * Gets webhooks map.
     *
     * @return Webhooks map indexed by extension name.
     */
    @SuppressWarnings("rawtypes")
    public Map<String, WebhookConfig> getWebhooks() {
        loadExternalIfAbsent("webhooks", Map.class);

        Map<String, WebhookConfig> webhooks = new HashMap<>();
        if (map.containsKey("webhooks")) {
            for (Object object : getMapProperty("webhooks").entrySet()) {
                Map.Entry entry = (Map.Entry) object;
                webhooks.put((String) entry.getKey(), new WebhookConfig((Map) entry.getValue()));
            }
        }
        return webhooks;
    }

    /**
     * Gets storage config.
     *
     * @return BasicConfig instance.
     */
    public BasicConfig getStorage() {
        loadExternalIfAbsent("storage", Map.class);
        return new BasicConfig(getMapProperty("storage"));
    }

    /**
     * Gets queue config.
     *
     * @return BasicConfig instance.
     */
    public BasicConfig getQueue() {
        loadExternalIfAbsent("queue", Map.class);
        return new BasicConfig(getMapProperty("queue"));
    }

    /**
     * Gets {@code queue.maxDeliverySeconds}: how long a queue delivery may run before it is treated as
     * hung, its claim no longer extended and the destination it was trying tried again.
     *
     * @return Seconds, above zero; 3600 by default.
     * @throws IllegalArgumentException If it is not above zero.
     */
    public long getQueueMaxDeliverySeconds() {
        long seconds = getQueue().getLongProperty("maxDeliverySeconds", 3600L);
        if (seconds <= 0) {
            throw new IllegalArgumentException("maxDeliverySeconds must be above 0: " + seconds);
        }
        return seconds;
    }

    /**
     * Gets per-message security record configuration.
     *
     * @return SecurityRecordConfig instance.
     */
    public SecurityRecordConfig getSecurityRecord() {
        return new SecurityRecordConfig(getMapProperty("securityRecord"));
    }

    /**
     * Gets relay config.
     *
     * @return BasicConfig instance.
     */
    public BasicConfig getRelay() {
        loadExternalIfAbsent("relay", Map.class);
        return new BasicConfig(getMapProperty("relay"));
    }

    /**
     * Gets IP pool config from relay config.
     *
     * @return IpPoolConfig instance.
     */
    public IpPoolConfig getIpPools() {
        loadExternalIfAbsent("relay", Map.class);
        return new IpPoolConfig(getMapProperty("relay"));
    }

    /**
     * Gets dovecot config.
     *
     * @return DovecotConfig instance.
     */
    public DovecotConfig getDovecot() {
        loadExternalIfAbsent("dovecot", Map.class);
        return new DovecotConfig(getMapProperty("dovecot"));
    }

    /**
     * Gets Stalwart direct-ingest config.
     *
     *  StalwartConfig instance.
     */
    public StalwartConfig getStalwart() {
        loadExternalIfAbsent("stalwart", Map.class);
        return new StalwartConfig(getMapProperty("stalwart"));
    }

    /**
     * Gets S3 storage config.
     *
     * @return S3Config instance.
     */
    public S3Config getS3() {
        loadExternalIfAbsent("s3", Map.class);
        return new S3Config(getMapProperty("s3"));
    }

    /**
     * Gets ClamAV config.
     *
     * @return BasicConfig instance.
     */
    public BasicConfig getClamAV() {
        loadExternalIfAbsent("clamav", Map.class);
        return new BasicConfig(getMapProperty("clamav"));
    }

    /**
     * Gets {@code clamav.scanAttachmentsTimeout}: the total time allowed for scanning one message's attachments.
     *
     * @return Seconds, above zero; 120 by default.
     * @throws IllegalArgumentException If it is not above zero.
     */
    public long getClamAVScanAttachmentsTimeout() {
        long seconds = getClamAV().getLongProperty("scanAttachmentsTimeout", 120L);
        if (seconds <= 0) {
            throw new IllegalArgumentException("scanAttachmentsTimeout must be above 0: " + seconds);
        }
        return seconds;
    }

    /**
     * Gets Rspamd config.
     *
     * @return RspamdConfig instance.
     */
    public RspamdConfig getRspamd() {
        loadExternalIfAbsent("rspamd", Map.class);
        
        if (map.containsKey("rspamd")) {
            return new RspamdConfig(getMapProperty("rspamd"));
        }
        return new RspamdConfig(new HashMap<>());
    }

    /**
     * Gets external scanner stages and policies.
     *
     * @return Scanner configuration.
     */
    public ScannerConfig getScanners() {
        loadExternalIfAbsent("scanners", Map.class);
        Map source = getMapProperty("scanners");
        ScannerSnapshot cached = scannerSnapshot;
        if (cached != null && cached.source() == source) {
            return cached.config();
        }
        // Validation is strict, so parse once per loaded map rather than once per message.
        ScannerConfig parsed = new ScannerConfig(source);
        scannerSnapshot = new ScannerSnapshot(source, parsed);
        return parsed;
    }

    /**
     * Gets Prometheus remote write config.
     *
     * @return BasicConfig instance.
     */
    public BasicConfig getPrometheus() {
        loadExternalIfAbsent("prometheus", Map.class);
        return new BasicConfig(getMapProperty("prometheus"));
    }

    /**
     * Gets users configuration.
     *
     * @return UsersConfig instance.
     */
    public UsersConfig getUsers() {
        loadExternalIfAbsent("users", Map.class);

        if (map.containsKey("users")) {
            return new UsersConfig(getMapProperty("users"));
        }
        return new UsersConfig(new HashMap<>());
    }

    /**
     * Is chaos headers enabled.
     * <p>WARNING: This feature is intended for testing purposes only.
     * Do NOT enable in production environments as it allows bypassing normal processing.
     *
     * @return Boolean (default: false).
     */
    public boolean isChaosHeaders() {
        return getBooleanProperty("chaosHeaders", false);
    }

    /**
     * Is filename override header (X-Robin-Filename) enabled.
     * <p>Lets a message consistently overwrite its own stored filename, so test cases
     * can fetch it back by a stable name via the API.
     * <p>WARNING: Do NOT enable in production. Intended strictly for development and
     * testing purposes.
     *
     * @return Boolean (default: false).
     */
    public boolean isRenameHeaderEnabled() {
        return getBooleanProperty("renameHeaderEnabled", false);
    }

    /**
     * Is XCLIENT extension enabled.
     * <p>WARNING: This feature is intended for development and testing purposes only.
     * Do NOT enable in production environments as XCLIENT allows clients to forge sender information.
     *
     * @return Boolean (default: false).
     */
    public boolean isXclientEnabled() {
        return getBooleanProperty("xclientEnabled", false);
    }

    /**
     * Applies magic replacement to string values in a configuration map.
     *
     * @param config Configuration map to process.
     * @return New map with magic replacements applied.
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> applyMagicToConfig(Map<String, Object> config) {
        Map<String, Object> processed = new HashMap<>();
        Session session = new Session();
        
        for (Map.Entry<String, Object> entry : config.entrySet()) {
            Object value = entry.getValue();
            if (value instanceof String) {
                processed.put(entry.getKey(), Magic.configMagicReplace((String) value, session));
            } else if (value instanceof List) {
                List<Object> list = new ArrayList<>();
                for (Object item : (List<?>) value) {
                    if (item instanceof String) {
                        list.add(Magic.configMagicReplace((String) item, session));
                    } else {
                        list.add(item);
                    }
                }
                processed.put(entry.getKey(), list);
            } else {
                processed.put(entry.getKey(), value);
            }
        }
        return processed;
    }


    /**
     * Gets scenarios map.
     *
     * @return Scenarios map.
     */
    @SuppressWarnings("rawtypes")
    public Map<String, ScenarioConfig> getScenarios() {
        loadExternalIfAbsent("scenarios", Map.class);

        Map<String, ScenarioConfig> scenarios = new HashMap<>();
        if (map.containsKey("scenarios")) {
            for (Object object : getMapProperty("scenarios").entrySet()) {
                Map.Entry entry = (Map.Entry) object;
                scenarios.put((String) entry.getKey(), new ScenarioConfig((Map) entry.getValue()));
            }
        }
        return scenarios;
    }

    /**
     * Gets bot configuration.
     *
     * @return BotConfig instance.
     */
    public BotConfig getBots() {
        loadExternalIfAbsent("bots", Map.class);

        if (map.containsKey("bots")) {
            return new BotConfig(getMapProperty("bots"));
        }
        // Return default config if not defined.
        return new BotConfig(null);
    }

    /**
     * Helper to lazily load an external JSON5 file into the root config map under the given key
     * if the key is absent and a config directory is available.
     *
     * @param key   Root key to populate in the map.
     * @param clazz Class to parse the JSON into (e.g., Map.class, List.class).
     */
    private void loadExternalIfAbsent(String key, Class<?> clazz) {
        if (map.containsKey(key) || resolvedExternalConfigs.contains(key) || configDir == null || !CONFIG_FILENAMES.containsKey(key)) {
            return;
        }

        synchronized (externalConfigLoadLock) {
            if (map.containsKey(key) || resolvedExternalConfigs.contains(key)) {
                return;
            }
            String filename = CONFIG_FILENAMES.get(key);
            String path = configDir + File.separator + filename;
            try {
                if (PathUtils.isFile(path)) {
                    String source = PathUtils.readFile(path, Charset.defaultCharset());
                    if (source.isBlank()) {
                        resolvedExternalConfigs.add(key);
                        return;
                    }
                    String content = Magic.streamMagicReplace(source);
                    Object parsed = new Gson().fromJson(SecretReferences.resolve(content), clazz);
                    if (parsed == null) {
                        throw new IOException("External configuration must contain a JSON object");
                    }
                    map.put(key, parsed);
                    recordLoadedSource(path, source);
                }
            } catch (IOException e) {
                throw new IllegalStateException("Failed to load external configuration " + key, e);
            }
            resolvedExternalConfigs.add(key);
        }
    }

    /**
     * Validates present external files before publishing a manual reload snapshot.
     */
    public void loadExternalConfigurations() {
        CONFIG_FILENAMES.keySet().forEach(key -> loadExternalIfAbsent(key, Map.class));
    }

    /**
     * Validates settings read only when first used, such as those of lookup connection pools,
     * so a bad value fails startup or a reload instead of the lookups that read it.
     * <p>Errors name the file and section of the setting, such as
     * {@code dovecot.json5 authSql: maxPoolSize must be between 1 and 64}, as several sections have
     * settings of the same name.
     *
     * @throws IllegalArgumentException If a setting is invalid.
     */
    public void validate() {
        // A root setting, in no section.
        validateSection("", "", this::getIpv6PrefixLength);
        validateSection("scanners", "", this::getScanners);
        validateSection("queue", "", this::getQueueMaxDeliverySeconds);
        validateSection("queue", "", () -> getQueue().getStringProperty("nodeId", ""));
        validateSection("queue", "retry", () -> new RetryConfig(getQueue().getMapProperty("retry")));
        validateSection("clamav", "", this::getClamAVScanAttachmentsTimeout);
        validateSection("smtpConfig", "", () -> getSmtpConfig().getProxyProtocolTrusted());
        validateSection("secureConfig", "", () -> getSecureConfig().getProxyProtocolTrusted());
        validateSection("submissionConfig", "", () -> getSubmissionConfig().getProxyProtocolTrusted());
        validateSection("adaptiveRate", "", () -> getAdaptiveRateConfig().isEnabled());
        validateSection("blocklist", "", () -> getBlocklistConfig().validate());
        validateSection("whitelist", "", () -> getWhitelistConfig().validate());
        validateSection("dovecot", "", () -> getDovecot().validate());
        validateSection("relay", "", this::validateRelay);
        validateSection("rspamd", "dkimSigning", () -> getRspamd().getDkimSigning().validate());
        validateSection("distributedRate", "", () -> {
            DistributedRateConfig distributedRate = getDistributedRateConfig();
            if (distributedRate.isEnabled()) {
                distributedRate.validate();
            }
        });
        validateSection("queue", "queueRedis", () -> {
            RedisConfig queueRedis = new RedisConfig(getQueue().getMapProperty("queueRedis"));
            if (queueRedis.getBooleanProperty("enabled", false)) {
                queueRedis.validate();
            }
        });
        validateSection("securityRecord", "", () -> getSecurityRecord().getOnFailure());
        validateSection("securityRecord", "pgsql", () -> {
            SecurityRecordConfig securityRecord = getSecurityRecord();
            if (securityRecord.isEnabled()) {
                securityRecord.getPgsql().validate();
            }
        });
        List<String> warnings = new ArrayList<>(scannerSizeWarnings());
        try {
            warnings.addAll(tlsWarnings());
        } catch (RuntimeException e) {
            // Only advice: a section it cannot read fails where it is used, as before.
            log.debug("Settings that require TLS not listed: {}", e.getMessage());
        }
        logNew(warnings);
    }

    /**
     * Warnings logged so far: a configuration is validated again by every reload, which would repeat them.
     */
    private static final Set<String> LOGGED_WARNINGS = ConcurrentHashMap.newKeySet();

    /**
     * Logs the warnings that were not logged before.
     *
     * @param warnings Warnings of a configuration.
     * @return Warnings logged.
     */
    static List<String> logNew(List<String> warnings) {
        List<String> added = warnings.stream().filter(LOGGED_WARNINGS::add).toList();
        added.forEach(log::warn);
        return added;
    }

    /**
     * Checks that the inbound relay can do what its settings ask, as no message would ever reach it otherwise.
     */
    private void validateRelay() {
        BasicConfig relay = getRelay();
        if (relay.getBooleanProperty("inboundEnabled") && relay.getBooleanProperty("tls")
                && "smtp".equalsIgnoreCase(relay.getStringProperty("protocol", ""))) {
            throw new IllegalArgumentException("tls: true needs protocol: \"esmtp\", as \"smtp\" greets with HELO,"
                    + " where a server cannot offer STARTTLS");
        }
    }

    /**
     * Names the settings that are on and only send over verified TLS. Earlier versions did not enforce them,
     * so after an upgrade mail waits for a server that does not pass: see the upgrade notes in doc/user/server.md.
     *
     * @return One warning for each setting.
     */
    List<String> tlsWarnings() {
        boolean verified = !isAllowSelfSigned();
        String starttls = " must offer STARTTLS" + (verified ? " with a certificate the truststore trusts for the"
                + " configured host" : "") + ", or its mail is deferred";
        List<String> warnings = new ArrayList<>();

        BasicConfig relay = getRelay();
        if (relay.getBooleanProperty("inboundEnabled") && relay.getBooleanProperty("tls")) {
            warnings.add("relay tls is on: " + relay.getStringProperty("host", "") + starttls);
        }

        ProxyConfig proxy = getProxy();
        if (proxy.isEnabled()) {
            List<String> hosts = proxy.getRules().stream().filter(ProxyRule::isTls)
                    .flatMap(rule -> rule.getHosts().stream()).distinct().toList();
            if (!hosts.isEmpty()) {
                warnings.add("proxy rules have tls on: each of " + String.join(", ", hosts) + starttls);
            }
        }

        DovecotConfig.SaveLmtp lmtp = getDovecot().getSaveLmtp();
        if (lmtp.isEnabled() && lmtp.isTls()) {
            warnings.add("dovecot saveLmtp.tls is on: each of " + String.join(", ", lmtp.getServers()) + starttls);
        }

        // With allowSelfSigned no certificate is checked, and HTTPS itself was always used.
        if (verified) {
            String https = " must have a certificate the truststore trusts for the host of its URL, or the call fails";
            List<String> webhooks = getWebhooks().entrySet().stream()
                    .filter(webhook -> webhook.getValue().isEnabled() && isHttps(webhook.getValue().getUrl()))
                    .map(Map.Entry::getKey).sorted().toList();
            if (!webhooks.isEmpty()) {
                warnings.add("webhooks call HTTPS endpoints (" + String.join(", ", webhooks) + "): each" + https);
            }

            StalwartConfig stalwart = getStalwart();
            if (stalwart.isEnabled() && isHttps(stalwart.getBaseUrl())) {
                warnings.add("stalwart baseUrl is HTTPS: it" + https + " and its mail is deferred");
            }
        }
        return warnings;
    }

    private static boolean isHttps(String url) {
        return url != null && url.trim().toLowerCase(Locale.ROOT).startsWith("https:");
    }

    /**
     * Finds listeners that accept messages larger than an external scanner is sent: each of those messages has
     * the stage's onFailure, which defers it on every retry or delivers it unscanned.
     *
     * @return Warnings naming both limits.
     */
    List<String> scannerSizeWarnings() {
        ScannerConfig scanners = getScanners();
        if (!scanners.isEnabled()) {
            return List.of();
        }
        Map<String, ListenerConfig> listeners = new LinkedHashMap<>();
        if (getSmtpPort() != 0) {
            listeners.put("smtpConfig", getSmtpConfig());
        }
        if (getSecurePort() != 0) {
            listeners.put("secureConfig", getSecureConfig());
        }
        if (getSubmissionPort() != 0) {
            listeners.put("submissionConfig", getSubmissionConfig());
        }
        List<String> warnings = new ArrayList<>();
        for (var listener : listeners.entrySet()) {
            int accepted = listener.getValue().getEmailSizeLimit();
            for (ScannerConfig.Stage stage : scanners.getUsedStages()) {
                if (accepted > stage.maxMessageBytes()) {
                    warnings.add(listener.getKey() + ".emailSizeLimit is " + accepted + " bytes, but scanner stage "
                            + stage.id() + " is sent at most " + stage.maxMessageBytes() + " bytes (maxMessageBytes): "
                            + "larger messages are never scanned and have its onFailure");
                }
            }
        }
        return warnings;
    }

    /**
     * Runs a section's validation, naming where the section is written in its error.
     *
     * @param key        Section key.
     * @param subsection Path within the section, or empty.
     * @param validation Validation.
     * @throws IllegalArgumentException If a setting is invalid, naming its file and section.
     */
    private void validateSection(String key, String subsection, Runnable validation) {
        try {
            validation.run();
        } catch (IllegalArgumentException e) {
            // A section loaded from its own file is named by the file; otherwise it is inline in the server file.
            String section = resolvedExternalConfigs.contains(key) ? subsection
                    : subsection.isEmpty() ? key : key + "." + subsection;
            String file = resolvedExternalConfigs.contains(key) ? CONFIG_FILENAMES.get(key) : fileName;
            throw new IllegalArgumentException(file + (section.isEmpty() ? "" : " " + section) + ": " + e.getMessage(), e);
        }
    }
}
