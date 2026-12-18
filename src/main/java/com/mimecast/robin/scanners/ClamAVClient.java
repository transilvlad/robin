package com.mimecast.robin.scanners;

import com.mimecast.robin.util.LogThrottle;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import xyz.capybara.clamav.ClamavClient;
import xyz.capybara.clamav.commands.scan.result.ScanResult;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.ByteArrayOutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * ClamAV antivirus scanner client.
 * <p>
 * This class provides functionality to scan files and streams for viruses
 * using the ClamAV antivirus engine through the capybara clamav-client library.
 * <p>Scans go to each address the host name resolves to in turn, and move to the
 * next address when one does not accept the connection, so one name can front
 * several ClamAV daemons. A scan the daemon drops, as one that is restarted does,
 * is tried once more, at another address when there is one, when its content
 * can be read again.
 * <p>A daemon that is down is logged once an hour, not for every scan.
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

    /**
     * The system resolver, as one instance so scans of each client share its lookups.
     */
    private static final AddressResolver SYSTEM_RESOLVER = InetAddress::getAllByName;

    /**
     * A host name and the resolver that looks it up.
     */
    private record Lookup(AddressResolver resolver, String host) {
    }

    /**
     * Lookups in progress. The JVM cannot interrupt a lookup, so scans that give up on a slow resolver leave its
     * thread behind; sharing one lookup of each name keeps that to one thread rather than one for each scan.
     */
    private static final Map<Lookup, CompletableFuture<InetAddress[]>> LOOKUPS = new ConcurrentHashMap<>();

    private static final ExecutorService LOOKUP_THREADS = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "clamav-name-lookups");
        thread.setDaemon(true);
        return thread;
    });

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
        this(host, port, timeoutSeconds, SYSTEM_RESOLVER);
    }

    /**
     * Creates a client that resolves the host name with the given resolver.
     *
     * @param host ClamAV hostname.
     * @param port ClamAV port.
     * @param timeoutSeconds Positive scan timeout in seconds.
     * @param resolver Resolves the host name once for each scan.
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
     * Opens the content of a scan from its start, as a new stream each time.
     */
    @FunctionalInterface
    public interface ScanSource {
        /**
         * Opens the content.
         *
         * @return A new stream at the start of the content.
         * @throws IOException If the content cannot be read.
         */
        InputStream open() throws IOException;
    }

    /**
     * Scan a file for viruses.
     *
     * @param file The file to scan.
     * @return The scan result object with status and details.
     * @throws IOException If the file cannot be read.
     */
    public ScanResult scanFile(File file) throws IOException {
        log.trace("Scanning file: {}", file.getAbsolutePath());
        return scan(() -> Files.newInputStream(file.toPath()));
    }

    /**
     * Scan a byte array for viruses.
     *
     * @param bytes The byte array to scan.
     * @return The scan result object with status and details.
     */
    public ScanResult scanBytes(byte[] bytes) {
        log.trace("Scanning byte array");
        viruses = null;
        return scan(new ByteArrayInputStream(bytes), () -> new ByteArrayInputStream(bytes));
    }

    /**
     * Scan an input stream for viruses.
     * <p>The stream cannot be read again, so a scan a daemon drops is not tried again.
     *
     * @param inputStream The input stream to scan.
     * @return The scan result object with status and details.
     */
    public ScanResult scanStream(InputStream inputStream) {
        log.trace("Scanning input stream");
        viruses = null;
        return scan(inputStream, null);
    }

    /**
     * Scan content the source can open again, so a scan a daemon drops is tried once more, at another address
     * when the host has one.
     *
     * @param source Opens the content from its start.
     * @return The scan result object with status and details.
     * @throws IOException If the content cannot be opened.
     */
    public ScanResult scan(ScanSource source) throws IOException {
        viruses = null;
        try (InputStream first = source.open()) {
            return scan(first, source);
        }
    }

    /**
     * Scans content, and when the daemon drops the scan, as one that is restarted does, scans it once more from
     * its start, at another address when the host has one, within the same timeout.
     * <p>A daemon drops a scan when it closes the connection before its verdict, or replies with a protocol
     * error, having misread the stream. A timeout or another error the daemon replies with is not tried again:
     * another daemon would take as long, or refuse the content too. A daemon that stops reading content over
     * its stream limit closes the connection too, so such content is sent twice before the scan fails.
     *
     * @param first Content of the first scan.
     * @param again Opens the content again for a second scan, or null when it cannot be read again.
     * @return The scan result object with status and details.
     */
    private ScanResult scan(InputStream first, ScanSource again) {
        // The library's INSTREAM transport has no socket/scan timeout. Keep its result types, but bound
        // the name lookup, connecting, upload and response with a deadline and a closable socket.
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        try {
            InetAddress[] addresses = resolve(deadlineNanos);
            try {
                return scanOnce(first, addresses, deadlineNanos, null);
            } catch (ScanDropped dropped) {
                if (again == null || remainingMillis(deadlineNanos) <= 0) {
                    throw dropped;
                }
                if (LogThrottle.due("ClamAV " + dropped.address + " dropped")) {
                    log.warn("ClamAV at {} dropped the scan, scanning again: {}",
                            dropped.address, dropped.getMessage());
                }
                try {
                    InputStream retry = again.open();
                    if (retry == first) {
                        // Not opened anew: only the rest of the content is left to read.
                        throw dropped;
                    }
                    try (retry) {
                        return scanOnce(retry, addresses, deadlineNanos, dropped.address);
                    }
                } catch (IOException e) {
                    if (e != dropped) {
                        e.addSuppressed(dropped);
                    }
                    throw e;
                }
            }
        } catch (IOException e) {
            if (LogThrottle.due("ClamAV " + host + ":" + port + " failed")) {
                log.error("ClamAV scan failed: {}", e.getMessage());
            }
            throw new UncheckedIOException("ClamAV scan failed", e);
        }
    }

    /**
     * Resolves the host name for a scan, waiting for it no later than the scan's deadline.
     *
     * @param deadlineNanos {@link System#nanoTime()} by which the scan must finish.
     * @return Addresses of the host name, at least one.
     * @throws IOException If the name does not resolve in time.
     */
    private InetAddress[] resolve(long deadlineNanos) throws IOException {
        Lookup key = new Lookup(resolver, host);
        CompletableFuture<InetAddress[]> lookup = LOOKUPS.computeIfAbsent(key, k -> CompletableFuture.supplyAsync(() -> {
            try {
                return k.resolver().resolve(k.host());
            } catch (UnknownHostException e) {
                throw new CompletionException(e);
            }
        }, LOOKUP_THREADS));
        lookup.whenComplete((addresses, e) -> LOOKUPS.remove(key, lookup));
        InetAddress[] addresses;
        try {
            addresses = lookup.get(Math.max(0, remainingMillis(deadlineNanos)), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new SocketTimeoutException("ClamAV host name lookup timed out: " + host);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted looking up ClamAV host name " + host);
        } catch (ExecutionException e) {
            // A new exception for each scan: scans that share the lookup add to the exception they throw.
            IOException failure = e.getCause() instanceof UnknownHostException
                    ? new UnknownHostException(e.getCause().getMessage())
                    : new IOException("ClamAV host name lookup failed: " + host);
            failure.initCause(e.getCause());
            throw failure;
        }
        if (addresses.length == 0) {
            throw new UnknownHostException(host);
        }
        return addresses;
    }

    /**
     * Scans content once, at the first address that accepts the connection.
     *
     * @param inputStream   Content to scan.
     * @param addresses     Addresses of the host name.
     * @param deadlineNanos {@link System#nanoTime()} by which the scan must finish.
     * @param dropped       Address that dropped this content's last scan, tried last; or null.
     * @return The scan result object with status and details.
     * @throws ScanDropped If the daemon dropped the scan.
     * @throws IOException  If the scan failed otherwise.
     */
    private ScanResult scanOnce(InputStream inputStream, InetAddress[] addresses, long deadlineNanos,
                                InetSocketAddress dropped) throws IOException {
        try (Socket socket = connect(addresses, deadlineNanos, dropped)) {
            long connected = System.nanoTime();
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
                        throw new EOFException("ClamAV closed the connection without a complete scan result");
                    }
                    if (response.size() >= 65536) {
                        throw new IOException("ClamAV scan response exceeds 64 KiB");
                    }
                    response.write(value);
                }
                String result = response.toString(StandardCharsets.UTF_8);
                if (result.startsWith("PROTOCOL ERROR")) {
                    // A daemon that is stopping may misread the stream and say so instead of closing the connection.
                    throw new ScanDropped((InetSocketAddress) socket.getRemoteSocketAddress(),
                            new IOException("ClamAV scan failed: " + result));
                }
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
                InetSocketAddress address = (InetSocketAddress) socket.getRemoteSocketAddress();
                if (expired.get() || e instanceof SocketTimeoutException) {
                    timedOut(address, connected, addresses.length);
                } else if (e instanceof SocketException || e instanceof EOFException) {
                    throw new ScanDropped(address, e);
                }
                throw e;
            } finally {
                deadline.cancel(false);
            }
        }
    }

    /**
     * A daemon dropped a scan: it closed the connection before its verdict, or misread the stream, as one that
     * is stopping does.
     */
    private static final class ScanDropped extends IOException {
        private final InetSocketAddress address;

        ScanDropped(InetSocketAddress address, IOException cause) {
            super(cause.getMessage(), cause);
            this.address = address;
        }
    }

    /**
     * Connects to the first address that accepts, starting from a
     * different address on each scan to spread scans across them.
     * <p>Addresses whose connection or scan timed out in the last minute, having had a fair
     * share of the time, are tried last, and after them the one that dropped the content's last scan.
     * Each address gets an equal share of the time left, so one that never
     * answers cannot use up the scan's whole timeout.
     *
     * @param addresses     Addresses of the host name.
     * @param deadlineNanos {@link System#nanoTime()} by which the scan must finish.
     * @param dropped       Address that dropped the content's last scan, or null.
     * @return A connected socket.
     * @throws IOException If no address accepted in time.
     */
    private Socket connect(InetAddress[] addresses, long deadlineNanos, InetSocketAddress dropped) throws IOException {
        List<InetSocketAddress> order = order(addresses, Math.floorMod(NEXT_ADDRESS.getAndIncrement(), addresses.length),
                port, System.nanoTime(), dropped);
        IOException failure = null;
        for (int i = 0; i < order.size(); i++) {
            long remaining = remainingMillis(deadlineNanos);
            if (remaining <= 0) {
                break;
            }
            InetSocketAddress address = order.get(i);
            Socket socket = new Socket();
            long start = System.nanoTime();
            try {
                socket.connect(address, (int) Math.max(1, remaining / (order.size() - i)));
                return socket;
            } catch (IOException e) {
                socket.close();
                if (e instanceof SocketTimeoutException) {
                    timedOut(address, start, order.size());
                }
                if (LogThrottle.due("ClamAV " + address + " refused")) {
                    log.warn("ClamAV at {} did not accept the connection: {}", address, e.getMessage());
                }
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
     * Orders the addresses of a scan: in turn from the given one, then those whose scan timed out recently,
     * then the one that dropped the content's last scan.
     *
     * @param addresses Addresses of the host name.
     * @param start     Index of the address to try first.
     * @param port      ClamAV port.
     * @param now       Current {@link System#nanoTime()}.
     * @param dropped   Address that dropped the content's last scan, or null.
     * @return Addresses to try, in order.
     */
    static List<InetSocketAddress> order(InetAddress[] addresses, int start, int port, long now,
                                         InetSocketAddress dropped) {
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
        if (dropped != null && order.remove(dropped)) {
            order.add(dropped);
        }
        return order;
    }

    /**
     * Marks an address whose connection or scan timed out, so it is tried last for a minute, when it had at least
     * half an equal share of the scan's timeout. One that ran out of the time other addresses left it, as the
     * second scan of content another daemon dropped late does, is not to blame.
     *
     * @param address   Address and port.
     * @param since     {@link System#nanoTime()} the address got the connection or scan.
     * @param addresses Number of addresses of the host name.
     */
    private void timedOut(InetSocketAddress address, long since, int addresses) {
        long now = System.nanoTime();
        if (now - since >= TimeUnit.MILLISECONDS.toNanos(timeoutMillis) / (2L * addresses)) {
            slow(address, now);
        }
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
     * Check if content the source can open again contains viruses.
     * <p>A scan a daemon drops is tried once more from the start of the content, at another address when
     * the host has one.
     *
     * @param source Opens the content from its start.
     * @return True if the content is infected, false if it's clean.
     * @throws IOException If the content cannot be opened.
     */
    public boolean isInfected(ScanSource source) throws IOException {
        return processScanResult(scan(source));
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
