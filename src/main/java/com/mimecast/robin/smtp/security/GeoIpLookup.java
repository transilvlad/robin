package com.mimecast.robin.smtp.security;

import com.maxmind.geoip2.DatabaseReader;
import com.maxmind.geoip2.exception.GeoIp2Exception;
import com.mimecast.robin.util.LogThrottle;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * Performs country lookups using an offline MaxMind GeoLite2 database.
 * <p>The {@link DatabaseReader} is initialized lazily on first use and is shared
 * across all calls. Use {@link #setReader(DatabaseReader)} to inject a mock reader
 * in tests without requiring an actual {@code .mmdb} file.
 */
public class GeoIpLookup {
    private static final Logger log = LogManager.getLogger(GeoIpLookup.class);

    /**
     * Minimum time between attempts to load a database that failed to load.
     */
    private static final long RETRY_INTERVAL_MILLIS = TimeUnit.MINUTES.toMillis(1);
    private static final LogThrottle UNUSABLE_LOG = new LogThrottle(Duration.ofMinutes(1));

    private static volatile DatabaseReader reader;
    private static volatile String loadedPath;
    private static volatile String failedPath;
    private static volatile long retryAtMillis;

    /**
     * Private constructor for utility class.
     */
    private GeoIpLookup() {
        throw new IllegalStateException("Utility class");
    }

    /**
     * Returns the ISO 3166-1 alpha-2 country code for the given IP address.
     * <p>Initializes the database reader from {@code databasePath} on first call
     * (or when the path changes). Returns {@code null} if the database is unavailable or
     * holds no countries, the IP cannot be resolved, or the IP is not found in the database.
     *
     * @param ipAddress    The IP address to look up.
     * @param databasePath Path to the MaxMind GeoLite2-Country {@code .mmdb} file.
     * @return ISO 3166-1 alpha-2 country code (e.g., "US"), or {@code null} if not found.
     */
    public static String getCountryCode(String ipAddress, String databasePath) {
        if (ipAddress == null || databasePath == null) {
            return null;
        }

        ensureReader(databasePath);
        if (reader == null) {
            return null;
        }

        try {
            InetAddress address = InetAddress.getByName(ipAddress);
            return reader.country(address).getCountry().getIsoCode();
        } catch (UnknownHostException e) {
            log.warn("Failed to parse IP address for GeoIP lookup: {}", ipAddress);
        } catch (GeoIp2Exception e) {
            log.debug("IP not found in GeoIP database: {}", ipAddress);
        } catch (IOException e) {
            log.warn("GeoIP lookup failed for {}: {}", ipAddress, e.getMessage());
        } catch (RuntimeException e) {
            // A database of another kind, such as one of networks, holds no countries.
            if (UNUSABLE_LOG.due(databasePath)) {
                log.error("GeoIP database {} cannot be used to look up countries: {}", databasePath, e.getMessage());
            }
        }

        return null;
    }

    /**
     * Initializes or re-initializes the database reader if the path has changed.
     * <p>A database that failed to load is retried at most once a minute, so a missing
     * or corrupt file does not cost every connection a lock, a load attempt and an error log.
     *
     * @param databasePath Path to the MaxMind database file.
     */
    private static void ensureReader(String databasePath) {
        if (isReady(databasePath) || isBackingOff(databasePath)) {
            return;
        }
        synchronized (GeoIpLookup.class) {
            if (isReady(databasePath) || isBackingOff(databasePath)) {
                return;
            }
            try {
                DatabaseReader newReader = new DatabaseReader.Builder(new File(databasePath)).build();
                reader = newReader;
                loadedPath = databasePath;
                failedPath = null;
                log.info("GeoIP database loaded from {}", databasePath);
            } catch (IOException e) {
                log.error("Failed to load GeoIP database from {}, retrying in {}s: {}",
                        databasePath, TimeUnit.MILLISECONDS.toSeconds(RETRY_INTERVAL_MILLIS), e.getMessage());
                reader = null;
                retryAtMillis = System.currentTimeMillis() + RETRY_INTERVAL_MILLIS;
                failedPath = databasePath;
            }
        }
    }

    /**
     * Checks if a reader for the given path is loaded.
     *
     * @param databasePath Path to the MaxMind database file.
     * @return True if the reader is loaded from this path.
     */
    private static boolean isReady(String databasePath) {
        return reader != null && databasePath.equals(loadedPath);
    }

    /**
     * Checks if the given path failed to load less than a retry interval ago.
     *
     * @param databasePath Path to the MaxMind database file.
     * @return True if loading should not be attempted yet.
     */
    private static boolean isBackingOff(String databasePath) {
        return databasePath.equals(failedPath) && System.currentTimeMillis() < retryAtMillis;
    }

    /**
     * Injects a pre-built {@link DatabaseReader} for use in tests.
     * <p>This avoids the need for an actual {@code .mmdb} file during unit testing.
     *
     * @param testReader The mock or pre-built database reader to use, or {@code null} to reset.
     */
    static void setReader(DatabaseReader testReader) {
        reader = testReader;
        loadedPath = null;
        failedPath = null;
    }
}
