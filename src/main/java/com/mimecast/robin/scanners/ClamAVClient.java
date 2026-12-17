package com.mimecast.robin.scanners;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import xyz.capybara.clamav.ClamavClient;
import xyz.capybara.clamav.commands.scan.result.ScanResult;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.DataOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * ClamAV antivirus scanner client.
 * <p>
 * This class provides functionality to scan files and streams for viruses
 * using the ClamAV antivirus engine through the capybara clamav-client library.
 * <p>Scans go to each address the host name resolves to in turn, and move to the
 * next address when one does not accept the connection, so one name can front
 * several ClamAV daemons.
 */
public class ClamAVClient {
    private static final Logger log = LogManager.getLogger(ClamAVClient.class);

    /**
     * Resolves a host name to the addresses scans may use.
     */
    @FunctionalInterface
    interface AddressResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private static final AtomicInteger NEXT_ADDRESS = new AtomicInteger();

    /**
     * How long an address whose scan timed out is tried last.
     * <p>A daemon that accepts connections but no longer answers then holds up one scan, not one in every few.
     */
    static final long SLOW_NANOS = TimeUnit.MINUTES.toNanos(1);

    /**
     * Addresses whose last scan timed out, with the {@link System#nanoTime()} until which they are tried last.
     */
    private static final Map<InetSocketAddress, Long> SLOW_UNTIL = new ConcurrentHashMap<>();

    private final String host;
    private final int port;
    private final AddressResolver resolver;
    private final int timeoutMillis;
    private Map<String, Collection<String>> viruses;

    private static final ScheduledThreadPoolExecutor SCAN_TIMEOUTS = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "clamav-scan-timeouts");
        thread.setDaemon(true);
        return thread;
    });

    static {
        SCAN_TIMEOUTS.setRemoveOnCancelPolicy(true);
    }

    /**
     * Constructor with default host and port.
     * <p>
     * Uses localhost:3310 which is the default for ClamAV daemon.
     */
    public ClamAVClient() {
        this("localhost", 3310);
    }

    /**
     * Constructor with specific host and port.
     *
     * @param host The ClamAV server host.
     * @param port The ClamAV server port.
     */
    public ClamAVClient(String host, int port) {
        this(host, port, 30);
    }

    /**
     * Creates a client with a bounded scan timeout, including blocked uploads.
     *
     * @param host ClamAV hostname.
     * @param port ClamAV port.
     * @param timeoutSeconds Positive scan timeout in seconds.
     */
    public ClamAVClient(String host, int port, int timeoutSeconds) {
        this(host, port, timeoutSeconds, InetAddress::getAllByName);
    }

    /**
     * Creates a client that resolves the host name with the given resolver.
     *
     * @param host ClamAV hostname.
     * @param port ClamAV port.
     * @param timeoutSeconds Positive scan timeout in seconds.
     * @param resolver Resolves the host name before each scan.
     */
    ClamAVClient(String host, int port, int timeoutSeconds, AddressResolver resolver) {
        if (timeoutSeconds <= 0) {
            throw new IllegalArgumentException("ClamAV timeout must be positive");
        }
        timeoutMillis = Math.multiplyExact(timeoutSeconds, 1000);
        this.host = host;
        this.port = port;
        this.resolver = resolver;
        log.trace("ClamAV client initialized with {}:{}", host, port);
    }

    /**
     * Gets a library client for the first address of the host name, resolved now rather than when this client
     * is created, so creating one for each message does no name lookup.
     *
     * @return Library client.
     * @throws UnknownHostException If the host name does not resolve.
     */
    private ClamavClient client() throws UnknownHostException {
        InetAddress[] addresses = resolver.resolve(host);
        if (addresses.length == 0) {
            throw new UnknownHostException(host);
        }
        return new ClamavClient(new InetSocketAddress(addresses[0], port));
    }

    /**
     * Ping the ClamAV server to check if it's available.
     *
     * @return True if the server responded to ping, false otherwise.
     */
    public boolean ping() {
        try {
            client().ping();
            log.trace("ClamAV server ping successful");
            return true;
        } catch (Exception e) {
            log.error("Failed to ping ClamAV server: {}", e.getMessage());
            return false;
        }
    }

    /**
     * Get the ClamAV server version.
     *
     * @return The server version as a string or empty if unable to retrieve.
     */
    public Optional<String> getVersion() {
        try {
            String version = client().version();
            log.trace("ClamAV server version: {}", version);
            return Optional.of(version);
        } catch (Exception e) {
            log.error("Failed to get ClamAV server version: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Scan a file for viruses.
     *
     * @param file The file to scan.
     * @return The scan result object with status and details.
     * @throws IOException If the file cannot be read.
     */
    public ScanResult scanFile(File file) throws IOException {
        viruses = null;
        log.trace("Scanning file: {}", file.getAbsolutePath());
        try (InputStream is = Files.newInputStream(file.toPath())) {
            return scanStream(is);
        }
    }

    /**
     * Scan a byte array for viruses.
     *
     * @param bytes The byte array to scan.
     * @return The scan result object with status and details.
     */
    public ScanResult scanBytes(byte[] bytes) {
        log.trace("Scanning byte array");
        return scanStream(new ByteArrayInputStream(bytes));
    }

    /**
     * Scan an input stream for viruses.
     *
     * @param inputStream The input stream to scan.
     * @return The scan result object with status and details.
     */
    public ScanResult scanStream(InputStream inputStream) {
        log.trace("Scanning input stream");
        viruses = null;
        // The library's INSTREAM transport has no socket/scan timeout. Keep its
        // result types, but bound connecting, upload and response with a closable socket.
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        try (Socket socket = connect(deadlineNanos)) {
            AtomicBoolean expired = new AtomicBoolean();
            var deadline = SCAN_TIMEOUTS.schedule(() -> {
                expired.set(true);
                try {
                    socket.close();
                } catch (IOException e) {
                    log.error("Unable to close timed-out ClamAV socket: {}", e.getMessage());
                }
            }, Math.max(1, remainingMillis(deadlineNanos)), TimeUnit.MILLISECONDS);
            try {
                socket.setSoTimeout(timeoutMillis);
                DataOutputStream output = new DataOutputStream(socket.getOutputStream());
                output.write("zINSTREAM\0".getBytes(StandardCharsets.US_ASCII));
                byte[] chunk = new byte[8192];
                int count;
                while ((count = inputStream.read(chunk)) != -1) {
                    if (count == 0) {
                        continue;
                    }
                    output.writeInt(count);
                    output.write(chunk, 0, count);
                }
                output.writeInt(0);
                output.flush();

                ByteArrayOutputStream response = new ByteArrayOutputStream();
                InputStream input = new BufferedInputStream(socket.getInputStream());
                int value;
                while ((value = input.read()) != 0) {
                    if (value == -1) {
                        throw new IOException("ClamAV closed the connection without a complete scan result");
                    }
                    if (response.size() >= 65536) {
                        throw new IOException("ClamAV scan response exceeds 64 KiB");
                    }
                    response.write(value);
                }
                String result = response.toString(StandardCharsets.UTF_8);
                if ("stream: OK".equals(result)) {
                    return ScanResult.OK.INSTANCE;
                }
                if (result.startsWith("stream: ") && result.endsWith(" FOUND")) {
                    String virus = result.substring("stream: ".length(), result.length() - " FOUND".length());
                    if (!virus.isBlank()) {
                        return new ScanResult.VirusFound(Map.of("stream", List.of(virus)));
                    }
                }
                throw new IOException("ClamAV scan failed: " + result);
            } catch (IOException e) {
                if (expired.get() || e instanceof SocketTimeoutException) {
                    slow((InetSocketAddress) socket.getRemoteSocketAddress(), System.nanoTime());
                }
                throw e;
            } finally {
                deadline.cancel(false);
            }
        } catch (IOException e) {
            log.error("ClamAV scan failed: {}", e.getMessage());
            throw new UncheckedIOException("ClamAV scan failed", e);
        }
    }

    /**
     * Connects to the first address of the host name that accepts, starting from a
     * different address on each scan to spread scans across them.
     * <p>Addresses whose connection or scan timed out in the last minute are tried last.
     * Each address gets an equal share of the time left, so one that never
     * answers cannot use up the scan's whole timeout.
     *
     * @param deadlineNanos {@link System#nanoTime()} by which the scan must finish.
     * @return A connected socket.
     * @throws IOException If no address accepted in time.
     */
    private Socket connect(long deadlineNanos) throws IOException {
        InetAddress[] addresses = resolver.resolve(host);
        if (addresses.length == 0) {
            throw new UnknownHostException(host);
        }
        List<InetSocketAddress> order = order(addresses, Math.floorMod(NEXT_ADDRESS.getAndIncrement(), addresses.length),
                port, System.nanoTime());
        IOException failure = null;
        for (int i = 0; i < order.size(); i++) {
            long remaining = remainingMillis(deadlineNanos);
            if (remaining <= 0) {
                break;
            }
            InetSocketAddress address = order.get(i);
            Socket socket = new Socket();
            try {
                socket.connect(address, (int) Math.max(1, remaining / (order.size() - i)));
                return socket;
            } catch (IOException e) {
                socket.close();
                if (e instanceof SocketTimeoutException) {
                    slow(address, System.nanoTime());
                }
                log.warn("ClamAV at {} did not accept the connection: {}", address, e.getMessage());
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            }
        }
        throw failure != null ? failure : new SocketTimeoutException("ClamAV connection timed out");
    }

    /**
     * Orders the addresses of a scan: in turn from the given one, then those whose scan timed out recently.
     *
     * @param addresses Addresses of the host name.
     * @param start     Index of the address to try first.
     * @param port      ClamAV port.
     * @param now       Current {@link System#nanoTime()}.
     * @return Addresses to try, in order.
     */
    static List<InetSocketAddress> order(InetAddress[] addresses, int start, int port, long now) {
        List<InetSocketAddress> order = new ArrayList<>(addresses.length);
        List<InetSocketAddress> slow = new ArrayList<>();
        for (int i = 0; i < addresses.length; i++) {
            InetSocketAddress address = new InetSocketAddress(addresses[(start + i) % addresses.length], port);
            Long until = SLOW_UNTIL.get(address);
            if (until != null && until - now > 0) {
                slow.add(address);
            } else {
                if (until != null) {
                    SLOW_UNTIL.remove(address, until);
                }
                order.add(address);
            }
        }
        order.addAll(slow);
        return order;
    }

    /**
     * Marks an address whose connection or scan timed out, so it is tried last for a minute.
     * <p>Drops the marks whose minute is over, so those of addresses the host name no longer gives do not stay.
     *
     * @param address Address and port.
     * @param now     {@link System#nanoTime()} of the timeout.
     */
    static void slow(InetSocketAddress address, long now) {
        SLOW_UNTIL.values().removeIf(until -> until - now <= 0);
        SLOW_UNTIL.put(address, now + SLOW_NANOS);
    }

    /**
     * Tells whether an address has a mark, over or not.
     *
     * @param address Address and port.
     * @return True if the address is marked.
     */
    static boolean marked(InetSocketAddress address) {
        return SLOW_UNTIL.containsKey(address);
    }

    private static long remainingMillis(long deadlineNanos) {
        return TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
    }

    /**
     * Check if a file contains viruses.
     *
     * @param file The file to scan.
     * @return True if the file is infected, false if it's clean.
     * @throws IOException If the file cannot be read.
     */
    public boolean isInfected(File file) throws IOException {
        return processScanResult(scanFile(file));
    }

    /**
     * Check if a byte array contains viruses.
     *
     * @param bytes The byte array to scan.
     * @return True if the byte array is infected, false if it's clean.
     */
    public boolean isInfected(byte[] bytes) {
        return processScanResult(scanBytes(bytes));
    }

    /**
     * Check if an input stream contains viruses.
     * <p>Streams content to ClamAV without buffering it all in memory.
     *
     * @param inputStream The input stream to scan.
     * @return True if the content is infected, false if it's clean.
     */
    public boolean isInfected(InputStream inputStream) {
        return processScanResult(scanStream(inputStream));
    }

    /**
     * Process a scan result to check for infections and log findings.
     *
     * @param result The scan result to process.
     * @return True if the scan result indicates an infection, false otherwise.
     */
    private boolean processScanResult(ScanResult result) {
        viruses = null;
        if (!(result instanceof ScanResult.OK) && !(result instanceof ScanResult.VirusFound)) {
            throw new IllegalStateException("ClamAV returned an invalid scan result");
        }
        boolean isInfected = result instanceof ScanResult.VirusFound;
        log.debug("ClamAV scan result: {}", isInfected ? "Virus Found" : "Clean");
        if (isInfected) {
            viruses = ((ScanResult.VirusFound) result).getFoundViruses();
            log.trace("ClamAV found viruses: {}", viruses);
        }
        return isInfected;
    }

    /**
     * Get the map of detected viruses after a scan.
     *
     * @return Map of virus names to affected files.
     */
    public Map<String, Collection<String>> getViruses() {
        return viruses;
    }
}
