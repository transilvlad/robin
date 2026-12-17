package com.mimecast.robin.main;

import com.mimecast.robin.config.server.ServerConfig;
import com.mimecast.robin.smtp.security.DefaultTLSSocket;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Loads a renewed TLS certificate without a restart.
 * <p>Every minute, the modification time and size of the configured PEM certificate and key, or
 * keystore, are compared with those last loaded. When they changed, they are loaded as at startup,
 * checks included, and new TLS handshakes use them; connections already encrypted keep the
 * certificate they started with. A certificate that fails the checks, such as one whose new key is
 * not written yet, is logged and the current one kept. It is tried again at every check, as what kept
 * it from loading, such as a key not yet readable or a certificate not yet valid, can pass without
 * the files changing.
 */
final class TlsCertificateWatcher {
    private static final Logger log = LogManager.getLogger(TlsCertificateWatcher.class);

    /**
     * How often the certificate files are checked.
     */
    static final long INTERVAL_SECONDS = 60;

    private static ScheduledExecutorService scheduler;

    private final Supplier<ServerConfig> config;
    private final Consumer<ServerConfig> loader;
    private List<String> loaded;
    private List<String> refused = List.of();

    /**
     * @param config Current server configuration, read at every check.
     * @param loader Loads and checks the configured certificate, throwing when it fails.
     */
    TlsCertificateWatcher(Supplier<ServerConfig> config, Consumer<ServerConfig> loader) {
        this.config = config;
        this.loader = loader;
        this.loaded = stamps(config.get());
    }

    /**
     * Starts checking the certificate loaded at startup, if TLS is on.
     */
    static synchronized void start() {
        ServerConfig serverConfig = Config.getServer();
        if (scheduler != null || (!serverConfig.isStartTls() && serverConfig.getSecurePort() == 0)) {
            return;
        }
        TlsCertificateWatcher watcher = new TlsCertificateWatcher(Config::getServer, Server::loadKeystore);
        scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "tls-certificate-watcher");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.scheduleWithFixedDelay(watcher::check, INTERVAL_SECONDS, INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    /**
     * Loads the certificate if its files changed since it was last loaded.
     *
     * @return True when a changed certificate was loaded.
     */
    synchronized boolean check() {
        ServerConfig serverConfig = config.get();
        List<String> current = stamps(serverConfig);
        if (current.equals(loaded)) {
            return false;
        }
        String previous = System.getProperty("javax.net.ssl.keyStore");
        try {
            loader.accept(serverConfig);
        } catch (RuntimeException e) {
            if (!current.equals(refused)) {
                refused = current;
                log.warn("Keeping the current TLS certificate; the changed one did not load and is tried again every "
                        + "minute: {}", e.getMessage());
            }
            return false;
        }
        loaded = current;
        DefaultTLSSocket.resetContextCache();
        removeGeneratedKeystore(previous);
        log.info("Loaded the changed TLS certificate; new connections use it");
        return true;
    }

    /**
     * Removes the keystore made from an earlier PEM certificate, once a new one replaced it.
     */
    private static void removeGeneratedKeystore(String previous) {
        if (previous == null || previous.equals(System.getProperty("javax.net.ssl.keyStore"))) {
            return;
        }
        Path path = Path.of(previous);
        if (path.getFileName().toString().startsWith("robin-ks-")) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException e) {
                log.debug("Could not remove the earlier keystore {}: {}", path, e.getMessage());
            }
        }
    }

    /**
     * Describes the certificate files configured, as loaded at startup.
     *
     * @return Path, modification time and size of each file; empty without TLS.
     */
    static List<String> stamps(ServerConfig serverConfig) {
        List<String> stamps = new ArrayList<>();
        if (!serverConfig.isStartTls() && serverConfig.getSecurePort() == 0) {
            return stamps;
        }
        List<String> files = serverConfig.getPemCertPath().isEmpty()
                ? List.of(serverConfig.getKeyStore())
                : List.of(serverConfig.getPemCertPath(), serverConfig.getPemKeyPath());
        for (String file : files) {
            try {
                Path path = Path.of(file);
                stamps.add(file + "@" + Files.getLastModifiedTime(path).toMillis() + ":" + Files.size(path));
            } catch (IOException | RuntimeException e) {
                stamps.add(file + "@missing");
            }
        }
        return stamps;
    }
}
