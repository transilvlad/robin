package com.mimecast.robin.main;

import com.mimecast.robin.auth.SqlAuthManager;
import com.mimecast.robin.bots.BotRetrySpool;
import com.mimecast.robin.config.DovecotConfig;
import com.mimecast.robin.config.server.BotConfig;
import com.mimecast.robin.config.server.DnsConfig;
import com.mimecast.robin.config.server.ServerConfig;
import com.mimecast.robin.db.SharedDataSource;
import com.mimecast.robin.endpoints.ApiEndpoint;
import com.mimecast.robin.endpoints.RobinServiceEndpoint;
import com.mimecast.robin.metrics.MetricsCron;
import com.mimecast.robin.queue.RelayQueueService;
import com.mimecast.robin.queue.PersistentQueue;
import com.mimecast.robin.queue.metrics.QueueMetrics;
import com.mimecast.robin.scanners.DkimSigningLookup;
import com.mimecast.robin.smtp.SmtpListener;
import com.mimecast.robin.smtp.audit.SecurityRecordWriter;
import com.mimecast.robin.smtp.metrics.SmtpMetrics;
import com.mimecast.robin.smtp.security.ConnectionStoreFactory;
import com.mimecast.robin.smtp.security.ConnectionTracker;
import com.mimecast.robin.smtp.security.DefaultTLSSocket;
import com.mimecast.robin.smtp.security.SharedLimitStore;
import com.mimecast.robin.storage.LmtpConnectionPool;
import com.mimecast.robin.storage.StorageCleaner;
import com.mimecast.robin.util.VaultClient;
import com.mimecast.robin.util.VaultClientFactory;
import com.mimecast.robin.util.VaultMagicProvider;

import org.xbill.DNS.Cache;
import org.xbill.DNS.DClass;
import org.xbill.DNS.ExtendedResolver;
import org.xbill.DNS.Lookup;
import org.xbill.DNS.SimpleResolver;

import javax.naming.ConfigurationException;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Main server class for the Robin SMTP server.
 *
 * <p>This class is responsible for initializing and managing the server's lifecycle.
 * <p>It loads configurations, sets up SMTP listeners, and starts various background services
 * such as service, API endpoints, and queue processing.
 *
 * <p>The server is started by calling the static {@link #run(String)} method with the path
 * to the configuration directory.
 *
 * <p>This class also handles graceful shutdown of the server and its components.
 *
 * @see SmtpListener
 * @see Foundation
 */
@SuppressWarnings("squid:S106")
public class Server extends Foundation {

    /**
     * List of active SMTP listener instances.
     * Using a standard ArrayList as the list is populated at startup and not modified thereafter.
     */
    private static final List<SmtpListener> listeners = new ArrayList<>();

    /**
     * How long SMTP sessions closed at the end of the shutdown grace get to end.
     */
    private static final long SESSION_CLOSE_WAIT_MILLIS = 2000L;

    /**
     * Executor service for running the SMTP listeners in separate threads.
     * This provides better resource management than creating individual threads.
     */
    private static ExecutorService listenerExecutor;

    /**
     * Executor service for processing bot requests.
     * <p>Bots analyze incoming emails and generate automated responses.
     * <p>Bounded by the {@code threads} and {@code queueSize} bot settings, so a flood of bot
     * messages cannot create unbounded threads; see {@link #reserveBotSlot()}.
     */
    protected static ExecutorService botExecutor;

    /**
     * Room for bot batches running or waiting, reserved before a message for bot addresses is accepted.
     */
    static volatile Semaphore botSlots;

    /**
     * Messages for bot addresses refused because every bot thread was busy and the queue was full.
     */
    private static final AtomicLong botRejections = new AtomicLong();

    /**
     * LMTP connection pool for limiting concurrent Dovecot LMTP deliveries.
     * <p>Prevents overwhelming Dovecot with too many concurrent connections.
     * <p>Only initialized when LMTP backend is enabled in dovecot configuration.
     */
    protected static LmtpConnectionPool lmtpPool;

    /**
     * Initializes and starts the Robin SMTP server.
     *
     * @param path The directory path containing the configuration files.
     * @throws ConfigurationException If there is an issue with the configuration files.
     */
    public static void run(String path) throws ConfigurationException {
        init(path); // Initialize foundation configuration.
        registerShutdownHook(); // Register shutdown hook for graceful termination.
        loadKeystore(); // Load SSL keystore.
        TlsCertificateWatcher.start(); // Load renewed certificates without a restart.
        startup(); // Start prerequisite services.

        // Create SMTP listeners based on configuration.
        ServerConfig serverConfig = Config.getServer();

        // Standard SMTP listener.
        if (serverConfig.getSmtpPort() != 0) {
            listeners.add(new SmtpListener(
                    serverConfig.getSmtpPort(),
                    serverConfig.getBind(),
                    serverConfig.getSmtpConfig(),
                    false,
                    false
            ));
        }

        // Secure SMTP (SMTPS) listener.
        if (serverConfig.getSecurePort() != 0) {
            listeners.add(new SmtpListener(
                    serverConfig.getSecurePort(),
                    serverConfig.getBind(),
                    serverConfig.getSecureConfig(),
                    true,
                    true
            ));
        }

        // Submission listener (MSA).
        if (serverConfig.getSubmissionPort() != 0) {
            listeners.add(new SmtpListener(
                    serverConfig.getSubmissionPort(),
                    serverConfig.getBind(),
                    serverConfig.getSubmissionConfig(),
                    false,
                    true
            ));
        }

        // Bind every listener before serving any, so a port that cannot be bound fails startup.
        for (SmtpListener listener : listeners) {
            try {
                listener.bind();
            } catch (IOException e) {
                throw new IllegalStateException("Unable to listen on port " + listener.getPort() + ": " + e.getMessage(), e);
            }
        }

        // Start listeners in the thread pool.
        if (!listeners.isEmpty()) {
            listenerExecutor = Executors.newFixedThreadPool(listeners.size());
            for (SmtpListener listener : listeners) {
                listenerExecutor.submit(listener::listen);
            }
        }
        HealthStatus.markStarted();
    }

    /**
     * Starts up the prerequisite services for the server.
     * This includes storage cleaning, queue management, service and API endpoints.
     */
    private static void startup() {
        configureDns(Config.getServer().getDnsConfig());

        // Wire the connection store (local or Redis) before any connections are accepted.
        ConnectionTracker.setStore(ConnectionStoreFactory.create(Config.getServer().getDistributedRateConfig()));
        SharedLimitStore.configure(Config.getServer().getDistributedRateConfig());

        // Initialize Vault integration for secrets management.
        initializeVault();

        // Fail before queue workers or listeners start when required SQL auth is unavailable.
        initializeSqlAuthentication(Config.getServer());

        // Reject invalid security record settings before mail is accepted; the database may still be down.
        SecurityRecordWriter.start();

        // Validate persisted work before storage cleanup can remove message files.
        PersistentQueue.getInstance();

        // Clean storage directory on startup.
        StorageCleaner.clean(Config.getServer().getStorage());

        // Start queued relay processing.
        RelayQueueService.run();

        // The first endpoint to start fixes the request time limit of both, so it is fitted to the
        // larger bodies of the API before the service endpoint starts.
        ApiEndpoint apiEndpoint = new ApiEndpoint();
        apiEndpoint.fitRequestTime(Config.getServer().getApi(), "API");

        // Start the service endpoint for monitoring.
        try {
            RobinServiceEndpoint serviceEndpoint = new RobinServiceEndpoint();
            serviceEndpoint.start(Config.getServer().getService());
        } catch (IOException e) {
            log.error("Unable to start monitoring endpoint: {}", e.getMessage());
        }
        // The endpoint registers the metric registries before it may be refused, so metrics are kept either way.
        SmtpMetrics.initialize();
        QueueMetrics.initialize();

        // Start the metrics remote write cron if configured.
        try {
            MetricsCron.run(Config.getServer().getPrometheus());
        } catch (Exception e) {
            log.error("Unable to start metrics cron: {}", e.getMessage());
        }

        // Start the API endpoint.
        try {
            apiEndpoint.start(Config.getServer().getApi());
        } catch (IOException e) {
            log.error("Unable to start API endpoint: {}", e.getMessage());
        }

        ServerConfig serverConfig = Config.getServer();

        // Initialize bot executor service.
        botSlots = newBotSlots(serverConfig.getBots());
        botExecutor = newBotExecutor(serverConfig.getBots());
        log.info("Bot processing thread pool initialized");

        // Start retries for report bot endpoint deliveries.
        try {
            BotRetrySpool.start(serverConfig.getBots().getRetry(),
                    Paths.get(serverConfig.getStorage().getStringProperty("path", "/tmp/store"), "bots"));
        } catch (Exception e) {
            log.error("Unable to start bot endpoint retries: {}", e.getMessage());
        }

        // Initialize LMTP connection pool if LMTP backend is enabled.
        try {
            DovecotConfig dovecotConfig = serverConfig.getDovecot();
            DovecotConfig.SaveLmtp lmtpConfig = dovecotConfig.getSaveLmtp();
            if (lmtpConfig.isEnabled()) {
                lmtpPool = new LmtpConnectionPool(
                        lmtpConfig.getConnectionPoolSize(),
                        lmtpConfig.getConnectionPoolTimeoutSeconds(),
                        lmtpConfig.getConnectionIdleTimeoutSeconds(),
                        lmtpConfig.getConnectionMaxLifetimeSeconds(),
                        lmtpConfig.getConnectionMaxMessagesPerConnection(),
                        lmtpConfig.getServers(),
                        lmtpConfig.getPort(),
                        lmtpConfig.isTls()
                );
            }
        } catch (Exception e) {
            log.warn("Failed to initialize LMTP connection pool: {}", e.getMessage());
        }

    }

    /**
     * Sets the resolvers and the response cache of every DNS lookup, from the {@code dns} configuration.
     * <p>The cache is that of class IN, which lookups use.
     *
     * @param dnsConfig DNS configuration.
     */
    static void configureDns(DnsConfig dnsConfig) {
        // When servers are listed, builds an ExtendedResolver so failed/timed-out
        // queries automatically retry against the next server in the list.
        List<String> dnsServers = dnsConfig.getServers();
        if (!dnsServers.isEmpty()) {
            try {
                java.time.Duration timeout = java.time.Duration.ofSeconds(dnsConfig.getTimeoutSeconds());
                SimpleResolver[] resolvers = dnsServers.stream()
                        .map(addr -> {
                            try {
                                SimpleResolver r = new SimpleResolver(addr);
                                r.setPort(dnsConfig.getPort());
                                r.setTimeout(timeout);
                                r.setTCP(dnsConfig.isTcp());
                                return r;
                            } catch (Exception e) {
                                log.warn("Invalid DNS server {}: {}", addr, e.getMessage());
                                return null;
                            }
                        })
                        .filter(r -> r != null)
                        .toArray(SimpleResolver[]::new);
                if (resolvers.length > 0) {
                    Lookup.setDefaultResolver(new ExtendedResolver(resolvers));
                    log.info("DNS resolvers: {} (timeout={}s, tcp={}, port={})",
                            dnsServers, dnsConfig.getTimeoutSeconds(), dnsConfig.isTcp(), dnsConfig.getPort());
                }
            } catch (Exception e) {
                log.warn("Failed to configure DNS resolvers {}: {}", dnsServers, e.getMessage());
            }
        }

        // Configure the shared dnsjava response cache.
        if (!dnsConfig.isCacheEnabled()) {
            // Replace the default cache with a zero-entry cache to effectively disable caching.
            Cache empty = new Cache();
            empty.setMaxEntries(0);
            empty.setMaxNCache(0);
            Lookup.setDefaultCache(empty, DClass.IN);
            log.info("DNS cache disabled");
        } else {
            Cache cache = Lookup.getDefaultCache(DClass.IN);
            if (dnsConfig.getCacheMaxEntries() > 0) {
                cache.setMaxEntries(dnsConfig.getCacheMaxEntries());
            }
            if (dnsConfig.getCacheMaxNegativeSeconds() > 0) {
                cache.setMaxNCache(dnsConfig.getCacheMaxNegativeSeconds());
            }
            log.info("DNS cache enabled (maxEntries={}, maxNegativeSeconds={})",
                    dnsConfig.getCacheMaxEntries() > 0 ? dnsConfig.getCacheMaxEntries() : "default",
                    dnsConfig.getCacheMaxNegativeSeconds() > 0 ? dnsConfig.getCacheMaxNegativeSeconds() : "default");
        }
    }

    static void initializeSqlAuthentication(ServerConfig config) {
        if (config.getDovecot().isAuthSqlEnabled()) {
            try {
                SqlAuthManager.init(SharedDataSource.getDataSource());
            } catch (RuntimeException e) {
                log.error("Required SQL authentication startup failed: {}", e.getMessage());
                throw new IllegalStateException("Cannot start with unavailable SQL authentication", e);
            }
        }
    }

    /**
     * Initializes HashiCorp Vault integration for secrets management.
     * Vault secrets can be used as magic variables in configurations.
     * Secrets are fetched on-demand and cached for performance.
     */
    private static void initializeVault() {
        try {
            ServerConfig serverConfig = Config.getServer();
            VaultClient vaultClient = VaultClientFactory.createFromConfig(serverConfig);
            VaultMagicProvider.initialize(vaultClient);

            if (vaultClient.isEnabled()) {
                log.info("Vault integration initialized successfully - secrets will be fetched on-demand");
            }
        } catch (Exception e) {
            log.error("Failed to initialize Vault integration, every setting that names a Vault secret fails: {}", e.getMessage());
            VaultMagicProvider.setUnavailable();
        }
    }


    /**
     * Registers a shutdown hook to ensure graceful termination of the server.
     * This hook will be called by the JVM on shutdown.
     */
    private static void registerShutdownHook() {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log.info("Service is shutting down.");
            HealthStatus.markStopping();

            // Shutdown all active listeners.
            for (SmtpListener listener : listeners) {
                if (listener != null && listener.getListener() != null) {
                    try {
                        listener.serverShutdown();
                    } catch (IOException e) {
                        log.error("Error shutting down listener on port {}: {}", listener.getPort(), e.getMessage());
                    }
                }
            }

            // Shutdown the listener executor service.
            if (listenerExecutor != null) {
                listenerExecutor.shutdown();
                try {
                    if (!listenerExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                        listenerExecutor.shutdownNow();
                    }
                } catch (InterruptedException e) {
                    listenerExecutor.shutdownNow();
                    Thread.currentThread().interrupt();
                }
            }

            // Let open SMTP sessions finish while the queue, bots and pools still take their mail.
            awaitSmtpSessions();

            // Shutdown the bot executor service, letting accepted bot messages finish.
            if (botExecutor != null) {
                shutdownBotExecutor(botExecutor, Config.getServer().getBots().getShutdownGraceSeconds());
            }

            // Stop bot endpoint retries; pending reports stay on disk.
            BotRetrySpool.stop();

            // Shutdown hooks run together: wait for the queue's running deliveries, which still use
            // the pools and shared limit slots closed below. Waits for the queue's own hook if it runs.
            RelayQueueService.shutdown();

            // Close LMTP connection pool if initialized.
            if (lmtpPool != null) {
                lmtpPool.close();
            }

            // Flush security records before shared pools close.
            SecurityRecordWriter.close();

            // Close shared DataSource if initialized.
            try {
                // Close shared SqlAuthManager first
                try {
                    SqlAuthManager.close();
                } catch (Exception ignore) {
                }
                SharedDataSource.close();
            } catch (Exception e) {
                log.warn("Error closing shared DataSource: {}", e.getMessage());
            }

            // Close DKIM signing pool if initialized.
            try {
                DkimSigningLookup.close();
            } catch (Exception e) {
                log.warn("Error closing DkimSigningLookup pool: {}", e.getMessage());
            }

            // Shutdown connection tracker store (releases Redis pool if applicable).
            try {
                ConnectionTracker.shutdown();
            } catch (Exception e) {
                log.warn("Error shutting down connection tracker: {}", e.getMessage());
            }

            // Release shared limit slots, so other nodes need not wait for them to expire.
            try {
                SharedLimitStore.configure(null);
            } catch (Exception e) {
                log.warn("Error closing shared limits: {}", e.getMessage());
            }

            log.info("Shutdown complete.");
        }));
    }

    /**
     * Waits up to {@code smtpShutdownGraceSeconds} for the SMTP sessions open at shutdown to end,
     * then closes the rest.
     */
    private static void awaitSmtpSessions() {
        long deadline = System.currentTimeMillis()
                + TimeUnit.SECONDS.toMillis(Config.getServer().getSmtpShutdownGraceSeconds());
        try {
            for (SmtpListener listener : listeners) {
                if (listener == null || listener.awaitSessions(deadline - System.currentTimeMillis())) {
                    continue;
                }
                int closed = listener.closeSessions();
                log.warn("Closed {} SMTP sessions on port {} still open after the shutdown grace", closed, listener.getPort());
                if (!listener.awaitSessions(SESSION_CLOSE_WAIT_MILLIS)) {
                    log.warn("SMTP sessions on port {} did not end after their sockets closed", listener.getPort());
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Loads the SSL keystore for secure connections.
     * The keystore path and password are read from the server configuration.
     */
    private static void loadKeystore() {
        loadKeystore(Config.getServer());
    }

    static void loadKeystore(ServerConfig serverConfig) {
        if (!serverConfig.isStartTls() && serverConfig.getSecurePort() == 0) {
            return;
        }
        String pemCert = serverConfig.getPemCertPath();
        String pemKey = serverConfig.getPemKeyPath();
        if (pemCert.isEmpty() != pemKey.isEmpty()) {
            throw new IllegalStateException("TLS requires both PEM certificate and private key");
        }

        // PEM takes precedence over JKS if both cert and key are configured.
        if (!pemCert.isEmpty() && !pemKey.isEmpty()) {
            String password = java.util.UUID.randomUUID().toString();
            try {
                loadPemKeystore(pemCert, pemKey, password);
                log.info("Loaded PEM certificate from {} and key from {}", pemCert, pemKey);
                return;
            } catch (Exception e) {
                log.error("Failed to load PEM certificate/key: {}", e.getMessage());
                throw new IllegalStateException("Cannot initialize configured TLS certificate and key", e);
            }
        }

        // Fall back to JKS keystore.
        String keyStorePath = serverConfig.getKeyStore();

        // Verify that the keystore file is readable.
        try {
            Files.readAllBytes(Paths.get(keyStorePath));
        } catch (IOException e) {
            log.error("Error reading keystore file [{}]: {}", keyStorePath, e.getMessage());
            throw new IllegalStateException("Cannot initialize configured TLS keystore", e);
        }
        String password = readKeystorePassword(serverConfig);
        try (var input = Files.newInputStream(Path.of(keyStorePath))) {
            KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
            store.load(input, password.toCharArray());
            boolean hasKey = false;
            var aliases = store.aliases();
            while (aliases.hasMoreElements()) {
                String alias = aliases.nextElement();
                if (store.isKeyEntry(alias) && store.getKey(alias, password.toCharArray()) instanceof PrivateKey) {
                    hasKey = true;
                }
            }
            if (!hasKey) {
                throw new IllegalStateException("TLS keystore contains no private key");
            }
        } catch (Exception e) {
            throw new IllegalStateException("Cannot initialize configured TLS keystore", e);
        }
        DefaultTLSSocket.setServerKeyStore(keyStorePath, password, null);
    }

    /**
     * Reads keystore password from file or falls back to plain text from config.
     */
    private static String readKeystorePassword(ServerConfig serverConfig) {
        String keyStorePasswordPath = serverConfig.getKeyStorePassword();
        try {
            return new String(Files.readAllBytes(Paths.get(keyStorePasswordPath)));
        } catch (IOException e) {
            log.warn("Keystore password could not be read from file, treating as plain text.");
            return keyStorePasswordPath;
        }
    }

    /**
     * Loads PEM certificate and private key, converts to PKCS12 keystore,
     * and sets it as the server keystore for TLS.
     *
     * @param certPath Path to PEM certificate file (may contain chain).
     * @param keyPath  Path to PEM private key file (PKCS8 format).
     * @param password Password for the generated PKCS12 keystore.
     */
    private static void loadPemKeystore(String certPath, String keyPath, String password) throws Exception {
        CertificateFactory cf = CertificateFactory.getInstance("X.509");

        // Load certificate chain.
        Collection<? extends Certificate> certs;
        try (BufferedInputStream fis = new BufferedInputStream(Files.newInputStream(Path.of(certPath)), 8192)) {
            certs = cf.generateCertificates(fis);
        }
        if (certs.isEmpty()) {
            throw new IllegalStateException("TLS certificate chain is empty");
        }
        for (Certificate cert : certs) {
            ((java.security.cert.X509Certificate) cert).checkValidity();
        }

        // Load private key (PKCS8 PEM).
        String keyPem = Files.readString(Path.of(keyPath));
        String keyBase64 = keyPem
                .replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "")
                .replaceAll("\\s", "");
        byte[] keyBytes = Base64.getDecoder().decode(keyBase64);
        PKCS8EncodedKeySpec spec = new PKCS8EncodedKeySpec(keyBytes);

        // Try RSA first, fall back to EC.
        PrivateKey key;
        try {
            key = KeyFactory.getInstance("RSA").generatePrivate(spec);
        } catch (Exception e) {
            key = KeyFactory.getInstance("EC").generatePrivate(spec);
        }
        String signatureAlgorithm = key.getAlgorithm().equals("RSA") ? "SHA256withRSA" : "SHA256withECDSA";
        var signature = java.security.Signature.getInstance(signatureAlgorithm);
        byte[] challenge = new byte[32];
        new java.security.SecureRandom().nextBytes(challenge);
        signature.initSign(key);
        signature.update(challenge);
        byte[] proof = signature.sign();
        signature.initVerify(certs.iterator().next().getPublicKey());
        signature.update(challenge);
        if (!signature.verify(proof)) {
            throw new IllegalStateException("TLS private key does not match the leaf certificate");
        }

        // Build PKCS12 keystore in memory.
        char[] pw = password.toCharArray();
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, pw);
        ks.setKeyEntry("robin", key, pw, certs.toArray(new Certificate[0]));

        // Write to temp file for system property.
        Path tempKs = Files.createTempFile("robin-ks-", ".p12");
        tempKs.toFile().deleteOnExit();
        try (OutputStream os = Files.newOutputStream(tempKs)) {
            ks.store(os, pw);
        }

        DefaultTLSSocket.setServerKeyStore(tempKs.toString(), password, "PKCS12");
    }

    /**
     * Gets the list of active {@link SmtpListener} instances.
     *
     * @return A list of {@link SmtpListener}s.
     */
    public static List<SmtpListener> getListeners() {
        return listeners;
    }

    /**
     * Gets the bot processing executor service.
     *
     * @return ExecutorService for bot processing, or null if not initialized.
     */
    public static ExecutorService getBotExecutor() {
        return botExecutor;
    }

    /**
     * Creates the bot executor: a fixed number of threads, idle ones stopping after a minute.
     * <p>Its queue is not bounded itself: {@link #reserveBotSlot()} bounds the batches running and waiting.
     *
     * @param config Bot configuration.
     * @return Bot executor.
     */
    /**
     * Creates the slots for the bot batches running and waiting: {@code threads} plus {@code queueSize}.
     *
     * @param config Bot configuration.
     * @return Bot slots.
     */
    static Semaphore newBotSlots(BotConfig config) {
        // Summed as long: a queueSize meant as unbounded would otherwise leave no slot at all.
        return new Semaphore((int) Math.min(Integer.MAX_VALUE, (long) config.getThreads() + config.getQueueSize()));
    }

    static ThreadPoolExecutor newBotExecutor(BotConfig config) {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(config.getThreads(), config.getThreads(),
                60L, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    /**
     * Reserves room for one bot batch, before a message for bot addresses is accepted.
     * <p>There is room for {@code threads} batches running and {@code queueSize} waiting. Without room the
     * message is refused with a temporary failure, so its sender retries it rather than an accepted message
     * going without its bot processing. Each reservation is released once with {@link #releaseBotSlot()}.
     *
     * @return True if reserved, or if bot batches are not bounded; false and counted if there is no room.
     */
    public static boolean reserveBotSlot() {
        Semaphore slots = botSlots;
        if (slots == null || slots.tryAcquire()) {
            return true;
        }
        botRejections.incrementAndGet();
        return false;
    }

    /**
     * Releases room reserved with {@link #reserveBotSlot()}.
     */
    public static void releaseBotSlot() {
        Semaphore slots = botSlots;
        if (slots != null) {
            slots.release();
        }
    }

    /**
     * Shuts the bot executor down, waiting for the batches running and waiting to finish.
     * <p>Batches still waiting after the grace are dropped and their number is logged.
     *
     * @param executor     Bot executor.
     * @param graceSeconds Seconds to wait.
     * @return Number of batches dropped.
     */
    static int shutdownBotExecutor(ExecutorService executor, long graceSeconds) {
        executor.shutdown();
        try {
            if (executor.awaitTermination(graceSeconds, TimeUnit.SECONDS)) {
                return 0;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        int dropped = executor.shutdownNow().size();
        log.error("Bot executor did not finish within {}s: interrupted running bots and dropped {} waiting messages",
                graceSeconds, dropped);
        return dropped;
    }

    /**
     * Gets the number of messages for bot addresses refused because bot processing was full.
     *
     * @return Refused message count since startup.
     */
    public static long getBotRejections() {
        return botRejections.get();
    }

    /**
     * Gets the LMTP connection pool.
     *
     * @return LmtpConnectionPool for limiting concurrent LMTP deliveries, or null if not initialized.
     */
    public static LmtpConnectionPool getLmtpPool() {
        return lmtpPool;
    }
}
