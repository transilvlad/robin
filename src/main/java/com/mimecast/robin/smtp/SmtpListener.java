package com.mimecast.robin.smtp;

import com.mimecast.robin.config.server.ListenerConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Server;
import com.mimecast.robin.smtp.metrics.SmtpMetrics;
import com.mimecast.robin.smtp.security.AdaptiveRateLimiter;
import com.mimecast.robin.smtp.security.BlocklistMatcher;
import com.mimecast.robin.smtp.security.ConnectionTracker;
import com.mimecast.robin.smtp.security.GeoIpAction;
import com.mimecast.robin.smtp.security.GeoIpMatcher;
import com.mimecast.robin.smtp.security.ProxyProtocol;
import com.mimecast.robin.smtp.security.WhitelistMatcher;
import com.mimecast.robin.util.LogThrottle;
import com.mimecast.robin.util.Sleep;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * SMTP socket listener for handling client connections.
 * <p>This class runs a {@link ServerSocket} bound to a configured network interface and port.
 * <p>For each accepted connection, it creates an {@link EmailReceipt} instance to handle the SMTP session.
 * <p>It uses a {@link ThreadPoolExecutor} to manage concurrent connections efficiently.
 *
 * @see EmailReceipt
 * @see Server
 */
public class SmtpListener {
    private static final Logger log = LogManager.getLogger(SmtpListener.class);

    /**
     * Pause after a failed {@code accept()} so a persistent error does not spin the acceptor.
     */
    private static final int ACCEPT_RETRY_DELAY_MILLIS = 100;

    /**
     * Reply to a client refused because this node is too busy.
     */
    private static final byte[] TOO_BUSY = (SmtpResponses.TOO_BUSY_421 + "\r\n").getBytes(StandardCharsets.US_ASCII);

    /**
     * Logs a persistent {@code accept()} failure once a minute rather than on every retry.
     */
    private final LogThrottle acceptFailureLog = new LogThrottle(Duration.ofMinutes(1));

    /**
     * The underlying server socket that listens for incoming connections.
     * <p>Volatile because health checks read it from other threads.
     */
    private volatile ServerSocket listener;

    /**
     * Set once {@link #listen()} has returned, whether binding failed or the socket closed.
     */
    private volatile boolean finished = false;

    /**
     * Thread pool for handling client connections.
     * Using a ThreadPoolExecutor allows for fine-tuning of thread management,
     * which is crucial for performance and resource control.
     */
    private final ThreadPoolExecutor executor;

    // Connections on this node, over every listener, from each tracked IP, from accept until they end.
    private static final Map<String, Integer> connectionsOnNode = new ConcurrentHashMap<>();

    // Connections on this node being checked against their per-IP limits or recorded.
    private static final Admissions checking = new Admissions();

    // Connections on this node that passed their per-IP limits and are being recorded.
    private static final Admissions admissions = new Admissions();

    /**
     * Connections being admitted, in the order they started, by IP.
     */
    private static final class Admissions {
        private final TreeMap<Long, String> admitting = new TreeMap<>();
        private long next;

        synchronized long start(String remoteIp) {
            long ticket = next++;
            admitting.put(ticket, remoteIp);
            return ticket;
        }

        /**
         * @return Connections that started before this one and are still being admitted.
         */
        synchronized int before(long ticket) {
            return admitting.headMap(ticket).size();
        }

        /**
         * @return Connections from the same IP that started before this one and are still being admitted.
         */
        synchronized int before(long ticket, String remoteIp) {
            return (int) admitting.headMap(ticket).values().stream().filter(remoteIp::equals).count();
        }

        synchronized void end(long ticket) {
            admitting.remove(ticket);
        }
    }

    /**
     * Flag to indicate a server shutdown is in progress.
     * This is used to gracefully stop the connection acceptance loop.
     */
    private volatile boolean serverShutdown = false;

    // Sockets of the sessions this listener is serving, closed when they outlast the shutdown grace.
    private final Set<Socket> sessions = ConcurrentHashMap.newKeySet();
    private volatile boolean closingSessions = false;

    private final int port;
    private final String bind;
    private final boolean secure;
    private final boolean submission;
    private final ListenerConfig config;

    // Load balancers whose PROXY protocol header gives the client's address, parsed once.
    private final List<WhitelistMatcher.Block> proxyProtocolTrusted;

    // How long a trusted load balancer has to send the PROXY protocol header.
    private static final int PROXY_HEADER_TIMEOUT_MILLIS = 10_000;

    /**
     * Constructs a new SmtpListener instance with the specified configuration.
     *
     * @param port       The port number to listen on.
     * @param bind       The network interface address to bind to.
     * @param config     The {@link ListenerConfig} containing listener-specific settings.
     * @param secure     {@code true} if the listener should handle secure (TLS) connections.
     * @param submission {@code true} if the listener is for mail submission (MSA).
     */
    public SmtpListener(int port, String bind, ListenerConfig config, boolean secure, boolean submission) {
        this.port = port;
        this.bind = bind;
        this.config = config;
        this.secure = secure;
        this.submission = submission;
        this.proxyProtocolTrusted = config.getProxyProtocolTrusted();

        // Initialize and configure the thread pool executor.
        this.executor = new ThreadPoolExecutor(
                config.getMinimumPoolSize(),
                config.getMaximumPoolSize(),
                config.getThreadKeepAliveTime(), TimeUnit.SECONDS,
                new SynchronousQueue<>(),
                new ThreadPoolExecutor.AbortPolicy()
        );
    }

    /**
     * Opens the server socket.
     * <p>The server binds every listener on its starting thread before it serves any, so a port that
     * cannot be bound fails startup.
     *
     * @throws IOException If the socket cannot be bound.
     */
    public void bind() throws IOException {
        if (listener == null) {
            listener = openServerSocket();
            log.info("Listening to [{}]:{}", bind, port);
            String warning = poolWarning(config, port);
            if (warning != null) {
                log.warn(warning);
            }
        }
    }

    /**
     * Describes a listener whose worker pool refuses connections before the connection limit does.
     * <p>The pool then decides who is refused, without regard to per-IP limits, so a few client IPs
     * can occupy every worker.
     *
     * @param config Listener configuration.
     * @param port   Listener port.
     * @return Warning, or null when the pool is at least the connection limit or DoS protection is off.
     */
    static String poolWarning(ListenerConfig config, int port) {
        if (!config.isDosProtectionEnabled() || config.getMaximumPoolSize() >= config.getMaxTotalConnections()) {
            return null;
        }
        return "SMTP listener on port " + port + " has maximumPoolSize " + config.getMaximumPoolSize()
                + " below maxTotalConnections " + config.getMaxTotalConnections()
                + ": busy workers, not the connection limits, decide who is refused; raise maximumPoolSize";
    }

    /**
     * Opens the server socket bound to the configured interface and port.
     *
     * @return The bound {@link ServerSocket}.
     * @throws IOException If the socket cannot be bound.
     */
    ServerSocket openServerSocket() throws IOException {
        return new ServerSocket(port, config.getBacklog(), InetAddress.getByName(bind));
    }

    /**
     * Starts the listener.
     * <p>This method opens the server socket, unless {@link #bind()} already did, and enters a loop to
     * accept incoming connections. Each new connection is passed to the thread pool for processing.
     */
    public void listen() {
        try {
            bind();

            acceptConnection();

        } catch (IOException e) {
            log.fatal("Error listening: {}", e.getMessage());

        } catch (RuntimeException | Error e) {
            // The server keeps no result of this thread, so nothing else would report it.
            log.fatal("Listener for port {} stopped: {}", port, e.toString());
            throw e;

        } finally {
            try {
                if (listener != null && !listener.isClosed()) {
                    listener.close();
                    log.info("Closed listener for port {}.", port);
                }
                executor.shutdown();
            } catch (Exception e) {
                log.info("Listener for port {} already closed.", port);
            }
            finished = true;
        }
    }

    /**
     * Accepts incoming connections in a loop until a shutdown is initiated.
     * For each connection, it submits a new {@link EmailReceipt} task to the thread pool.
     * Connections from blocked IP addresses are immediately rejected.
     * <p>A connection from a trusted load balancer is handed to a worker at once, to read its
     * PROXY protocol header there, and checked by the client address the header gives.
     * <p>A failed {@code accept()}, such as when the process runs out of file descriptors,
     * is logged at most once a minute and retried after a short pause instead of stopping the listener.
     * A failure while admitting one client closes only that client's socket, as does a worker thread that
     * cannot be started.
     */
    private void acceptConnection() {
        while (!serverShutdown && !listener.isClosed()) {
            Socket sock;
            try {
                sock = listener.accept();
            } catch (IOException e) {
                if (serverShutdown || listener.isClosed()) {
                    break;
                }
                if (acceptFailureLog.due("accept")) {
                    log.error("Error accepting connection on port {}: {}", port, e.getMessage());
                }
                Sleep.nap(ACCEPT_RETRY_DELAY_MILLIS);
                continue;
            }

            if (!proxyProtocolTrusted.isEmpty() && ProxyProtocol.isTrusted(sock.getInetAddress(), proxyProtocolTrusted)) {
                try {
                    executor.execute(() -> {
                        InetAddress client = readProxyHeader(sock);
                        if (client != null) {
                            safeAdmit(sock, client, true);
                        }
                    });
                } catch (RejectedExecutionException | OutOfMemoryError e) {
                    refuseUnserved(sock, e);
                }
                continue;
            }
            safeAdmit(sock, sock.getInetAddress(), false);
        }
    }

    /**
     * Admits a connection, closing only its socket if admission fails unexpectedly.
     * <p>A broken blocklist, whitelist or GeoIP configuration must not stop the listener.
     *
     * @param sock     The accepted socket.
     * @param client   The client's address.
     * @param onWorker True when called on a worker.
     */
    private void safeAdmit(Socket sock, InetAddress client, boolean onWorker) {
        try {
            admit(sock, client, onWorker);
        } catch (RuntimeException e) {
            log.error("Error admitting connection from {} on port {}: {}", client.getHostAddress(), port, e.getMessage());
            closeSocket(sock);
        }
    }

    /**
     * Checks a connection by its client's address and serves it, or closes it.
     *
     * @param sock     The accepted socket.
     * @param client   The client's address: the peer's, or the one its PROXY protocol header gave.
     * @param onWorker True when called on a worker, as for a connection from a trusted load balancer,
     *                 which then serves the connection itself.
     */
    private void admit(Socket sock, InetAddress client, boolean onWorker) {
        String remoteIp = client.getHostAddress();

        // Check if the IP is blocked.
        if (BlocklistMatcher.isBlocked(remoteIp, Config.getServer().getBlocklistConfig())) {
            log.warn("Dropping connection from blocked IP: {}", remoteIp);
            try {
                sock.close();
            } catch (IOException e) {
                log.debug("Error closing blocked socket: {}", e.getMessage());
            }
            return;
        }

        // Check if the IP is whitelisted (bypasses DoS limits and RBL).
        boolean whitelisted = WhitelistMatcher.isWhitelisted(remoteIp, Config.getServer().getWhitelistConfig());
        if (whitelisted) {
            SmtpMetrics.incrementWhitelistBypass();
            log.info("Whitelisted connection from {}: bypassing DoS limits", remoteIp);
        }

        // Check GeoIP policy for non-whitelisted IPs.
        boolean geoLimited = false;
        if (!whitelisted) {
            GeoIpAction geoAction = GeoIpMatcher.check(remoteIp, Config.getServer().getGeoIpConfig());
            if (geoAction == GeoIpAction.BLOCK) {
                log.warn("Dropping connection from GeoIP-blocked country: {}", remoteIp);
                SmtpMetrics.incrementGeoIpBlockRejection();
                closeSocket(sock);
                return;
            }
            geoLimited = geoAction == GeoIpAction.LIMIT;
            if (geoLimited) {
                SmtpMetrics.incrementGeoIpLimitApplied();
            }
        }

        // A trusted load balancer naming no client connects for itself, as for its health checks,
        // which are more frequent than the limits let one client connect.
        boolean balancer = onWorker && client.equals(sock.getInetAddress());
        // DoS protections apply unless the IP is whitelisted.
        final boolean tracked = config.isDosProtectionEnabled() && !whitelisted && !balancer;
        // Per-IP limits count IPv6 clients per prefix; the key is computed once for the whole connection.
        final String trackingKey = ConnectionTracker.trackingKey(remoteIp);
        // Adaptive limits read the connections of every node, so they apply on the worker.
        if (tracked && !reserveOnNode(sock, named(remoteIp, trackingKey), trackingKey, maxPerIp(config, geoLimited))) {
            return;
        }
        final boolean isWhitelisted = whitelisted;
        final boolean isGeoLimited = geoLimited;
        try {
            if (onWorker) {
                serve(sock, client, trackingKey, tracked, isGeoLimited, isWhitelisted);
                return;
            }
            executor.execute(() -> serve(sock, client, trackingKey, tracked, isGeoLimited, isWhitelisted));
        } catch (RejectedExecutionException | OutOfMemoryError e) {
            refuseUnserved(sock, e);
            if (tracked) {
                releaseOnNode(trackingKey);
            }
        }
    }

    /**
     * Refuses a connection no worker can serve: every worker is busy, or a worker thread cannot be
     * started, as when the process is at its thread limit. Neither stops the listener.
     *
     * @param sock  The socket to refuse.
     * @param cause Why no worker took the connection.
     */
    private void refuseUnserved(Socket sock, Throwable cause) {
        if (cause instanceof OutOfMemoryError) {
            if (acceptFailureLog.due("worker")) {
                log.error("SMTP listener on port {} cannot start a worker: {}", port, cause.getMessage());
            }
        } else {
            log.warn("SMTP listener overloaded on port {}; closing unserved connection", port);
        }
        SmtpMetrics.incrementDosConnectionLimitRejection();
        refuseBusy(sock);
    }

    /**
     * Reads the PROXY protocol header of a connection from a trusted load balancer.
     *
     * @param sock The accepted socket.
     * @return The client's address, or null when the header is missing or malformed and the socket is closed.
     */
    private InetAddress readProxyHeader(Socket sock) {
        sessions.add(sock);
        try {
            if (closingSessions) {
                throw new IOException("Shutting down");
            }
            sock.setSoTimeout(PROXY_HEADER_TIMEOUT_MILLIS);
            return ProxyProtocol.readSource(sock.getInputStream(), sock.getInetAddress());
        } catch (IOException e) {
            log.warn("Dropping connection from load balancer {}: {}", sock.getInetAddress().getHostAddress(), e.getMessage());
            closeSocket(sock);
            return null;
        } finally {
            sessions.remove(sock);
        }
    }

    /**
     * Counts a connection from an IP on this node, unless the IP already has as many connections
     * on this node as the per-IP limit allows in all.
     * <p>Checked in process before the checks that may read Redis: on the accept thread, so connections
     * from an IP flooding this node are rejected at once, without each taking a worker to be checked,
     * or, for a connection through a trusted load balancer, on the worker that read its PROXY header.
     *
     * @param sock     The socket, closed when rejected.
     * @param client   The client as log lines name it.
     * @param remoteIp The remote IP address, or its IPv6 tracking prefix.
     * @param maxPerIp The per-IP connection limit, or 0 for none.
     * @return True if the connection is counted, and must be released when it ends.
     */
    private boolean reserveOnNode(Socket sock, String client, String remoteIp, int maxPerIp) {
        boolean[] reserved = new boolean[1];
        connectionsOnNode.compute(remoteIp, (ip, count) -> {
            int current = count == null ? 0 : count;
            if (maxPerIp > 0 && current >= maxPerIp) {
                return count;
            }
            reserved[0] = true;
            return current + 1;
        });
        if (!reserved[0]) {
            log.warn("Rejecting connection from {}: per-IP connection limit reached on this node ({} connections)",
                    client, maxPerIp);
            SmtpMetrics.incrementDosConnectionLimitRejection();
            closeSocket(sock);
        }
        return reserved[0];
    }

    /**
     * Names a client for log lines: by its address, beside the IPv6 prefix its connections are counted
     * under when that takes in other addresses.
     *
     * @param remoteIp    The remote IP address.
     * @param trackingKey The connection tracking key of the address.
     * @return The name.
     */
    private static String named(String remoteIp, String trackingKey) {
        return trackingKey.equals(remoteIp) || trackingKey.endsWith("/128") ? remoteIp : remoteIp + " (" + trackingKey + ")";
    }

    private static void releaseOnNode(String remoteIp) {
        connectionsOnNode.computeIfPresent(remoteIp, (ip, count) -> count == 1 ? null : count - 1);
    }

    /**
     * Serves an accepted connection on a worker thread.
     * <p>Connection limits are checked here rather than in the accept loop, since they may consult
     * the distributed rate limiting Redis, whose latency must never hold up accepting connections.
     * A failure while checking them closes only this connection's socket.
     *
     * @param sock        The accepted socket.
     * @param client      The client's address.
     * @param trackingKey The connection tracking key of the client's address.
     * @param tracked     True if DoS protections apply to the connection.
     * @param geoLimited  True if the connection originates from a GeoIP-limited country.
     * @param whitelisted True if the IP is whitelisted.
     */
    private void serve(Socket sock, InetAddress client, String trackingKey, boolean tracked, boolean geoLimited,
                       boolean whitelisted) {
        String remoteIp = client.getHostAddress();
        try {
            if (tracked && !admitConnection(sock, named(remoteIp, trackingKey), trackingKey, geoLimited,
                    AdaptiveRateLimiter.applyAdaptiveLimits(config, Config.getServer().getAdaptiveRateConfig()))) {
                return;
            }
            if (client.equals(sock.getInetAddress())) {
                log.info("Accepted connection from {}:{} on port {}.", remoteIp, sock.getPort(), port);
            } else {
                log.info("Accepted connection from {} through {}:{} on port {}.", remoteIp,
                        sock.getInetAddress().getHostAddress(), sock.getPort(), port);
            }
            sessions.add(sock);
            try {
                if (closingSessions) {
                    return;
                }
                new EmailReceipt(sock, client, config, secure, submission, whitelisted)
                        .setActiveWorkers(executor::getActiveCount)
                        .run();
            } catch (Exception e) {
                SmtpMetrics.incrementEmailReceiptException(e.getClass().getSimpleName());
                log.error("Email receipt unexpected exception: {}", e.getMessage());
            } finally {
                sessions.remove(sock);
                closeSocket(sock);
                if (tracked) {
                    ConnectionTracker.recordDisconnection(trackingKey);
                }
            }
        } catch (RuntimeException e) {
            log.error("Error admitting connection from {} on port {}: {}", remoteIp, port, e.getMessage());
            closeSocket(sock);
        } finally {
            if (tracked) {
                releaseOnNode(trackingKey);
            }
        }
    }

    /**
     * Checks the connection limits and records the connection.
     * <p>No lock is held while the counts are read or the connection recorded, so a slow shared
     * store holds up only the connections waiting on it. Connections from the same IP still being
     * admitted when this one started count against its per-IP limits as taken: one that has finished
     * was recorded first, so the counts read hold it. So of two connections from one IP admitted
     * together the later always counts the earlier, and the per-IP limits hold on this node, as when
     * the accept loop checked them one at a time. One recorded while the counts are read may be
     * counted twice, which only errs on the side of the limits.
     * <p>The global limit counts the connections already being recorded as taken, so connections
     * from different IPs admitted together cannot pass it either.
     *
     * @param sock       The socket, closed when rejected.
     * @param client     The client as log lines name it.
     * @param remoteIp   The remote IP address, or its IPv6 tracking prefix.
     * @param geoLimited True if the connection originates from a GeoIP-limited country.
     * @param effective  The effective listener limits.
     * @return True if the connection is admitted.
     */
    boolean admitConnection(Socket sock, String client, String remoteIp, boolean geoLimited, ListenerConfig effective) {
        long check = checking.start(remoteIp);
        try {
            if (!checkConnectionLimits(sock, client, remoteIp, geoLimited, effective, checking.before(check, remoteIp))) {
                return false;
            }
            long ticket = admissions.start(remoteIp);
            try {
                if (!checkTotalConnections(sock, client, effective, ticket)) {
                    return false;
                }
                ConnectionTracker.recordConnection(remoteIp);
                return true;
            } finally {
                admissions.end(ticket);
            }
        } finally {
            checking.end(check);
        }
    }

    /**
     * Checks the global connection limit, which is this node's: its own connections are counted,
     * also when counts are shared between nodes.
     * <p>Connections that started being recorded earlier, and still are, are counted as taken; one
     * that has finished was recorded first, so the total read after counting them holds it. So of
     * two connections admitted together the later always counts the earlier, and the limit is not
     * passed. One recorded while the total is read may be counted twice, which only errs on the
     * side of the limit.
     *
     * @param sock      The socket, closed when rejected.
     * @param client    The client as log lines name it.
     * @param effective The effective listener limits.
     * @param ticket    The connection's place among those being recorded.
     * @return True if the connection is within the limit.
     */
    private boolean checkTotalConnections(Socket sock, String client, ListenerConfig effective, long ticket) {
        int maxTotal = effective.getMaxTotalConnections();
        if (maxTotal <= 0) {
            return true;
        }
        int earlier = admissions.before(ticket);
        if (ConnectionTracker.getNodeActiveConnections() + earlier >= maxTotal) {
            log.warn("Rejecting connection from {}: global connection limit reached ({} connections)",
                    client, maxTotal);
            SmtpMetrics.incrementDosConnectionLimitRejection();
            refuseBusy(sock);
            return false;
        }
        return true;
    }

    private static int maxPerIp(ListenerConfig effective, boolean geoLimited) {
        return geoLimited
                ? AdaptiveRateLimiter.reduce(effective.getMaxConnectionsPerIp(), 0.5)
                : effective.getMaxConnectionsPerIp();
    }

    /**
     * Checks the per-IP connection limits for DoS protection.
     * <p>The effective limits apply adaptive rate limiting if configured, which may reduce limits
     * under high server load.
     * <p>If {@code geoLimited} is true, per-IP and per-window limits are additionally halved.
     *
     * @param sock       The socket to potentially close.
     * @param client     The client as log lines name it.
     * @param remoteIp   The remote IP address, or its IPv6 tracking prefix.
     * @param geoLimited True if the connection originates from a GeoIP-limited country.
     * @param effective  The effective listener limits.
     * @param admitting  Connections from the IP being admitted, which the counts may not hold yet.
     * @return True if connection should be accepted, false if rejected.
     */
    private boolean checkConnectionLimits(Socket sock, String client, String remoteIp, boolean geoLimited,
                                          ListenerConfig effective, int admitting) {
        // Check per-IP connection limit (halved for GeoIP-limited countries).
        int maxPerIp = maxPerIp(effective, geoLimited);
        int currentConnections = ConnectionTracker.getActiveConnections(remoteIp) + admitting;
        if (maxPerIp > 0 && currentConnections >= maxPerIp) {
            log.warn("Rejecting connection from {}: per-IP connection limit reached ({}/{} connections)",
                    client, currentConnections, maxPerIp);
            SmtpMetrics.incrementDosConnectionLimitRejection();
            closeSocket(sock);
            return false;
        }

        // Check connection rate limit (halved for GeoIP-limited countries).
        int maxPerWindow = geoLimited
                ? AdaptiveRateLimiter.reduce(effective.getMaxConnectionsPerWindow(), 0.5)
                : effective.getMaxConnectionsPerWindow();
        int windowSeconds = effective.getRateLimitWindowSeconds();
        if (maxPerWindow > 0 && windowSeconds > 0) {
            int recentConnections = ConnectionTracker.getRecentConnectionCount(remoteIp, windowSeconds) + admitting;
            if (recentConnections >= maxPerWindow) {
                log.warn("Rejecting connection from {}: rate limit exceeded ({} connections in {}s window)",
                        client, recentConnections, windowSeconds);
                SmtpMetrics.incrementDosRateLimitRejection();
                closeSocket(sock);
                return false;
            }
        }

        return true;
    }

    /**
     * Tells a client that this node is too busy, so it tries again later, and closes its socket.
     * <p>The reply is written on a plain listener only: an implicit TLS client expects a handshake.
     * It is a few bytes on a socket just accepted, whose send buffer is empty, so the write does not
     * block, also on the accept thread.
     *
     * @param sock The socket to refuse.
     */
    private void refuseBusy(Socket sock) {
        if (!secure) {
            try {
                sock.getOutputStream().write(TOO_BUSY);
            } catch (IOException e) {
                log.debug("Error writing busy reply: {}", e.getMessage());
            }
        }
        closeSocket(sock);
    }

    /**
     * Safely closes a socket.
     *
     * @param sock The socket to close.
     */
    private void closeSocket(Socket sock) {
        try {
            sock.close();
        } catch (IOException e) {
            log.debug("Error closing rejected socket: {}", e.getMessage());
        }
    }

    /**
     * Initiates a graceful shutdown of the listener.
     * <p>This method gracefully shuts down the listener by closing the server socket
     * and terminating the thread pool.
     *
     * @throws IOException If an I/O error occurs when closing the socket.
     */
    public void serverShutdown() throws IOException {
        serverShutdown = true;
        if (listener != null) {
            listener.close();
        }
        executor.shutdown();
    }

    /**
     * Waits for the sessions open when the listener shut down to end.
     *
     * @param timeoutMillis Longest wait in milliseconds.
     * @return True if no session is left, or the listener is not shut down.
     * @throws InterruptedException If interrupted while waiting.
     */
    public boolean awaitSessions(long timeoutMillis) throws InterruptedException {
        return !executor.isShutdown() || executor.awaitTermination(Math.max(0, timeoutMillis), TimeUnit.MILLISECONDS);
    }

    /**
     * Closes the sockets of the sessions still open, ending them without a reply.
     * <p>A session closed before its client's final dot has not accepted that message,
     * so the client sends it again later.
     *
     * @return Sessions closed.
     */
    public int closeSessions() {
        closingSessions = true;
        int closed = 0;
        for (Socket sock : sessions) {
            closeSocket(sock);
            closed++;
        }
        return closed;
    }

    /**
     * Gets the underlying {@link ServerSocket} instance.
     *
     * @return The {@link ServerSocket} instance.
     */
    public ServerSocket getListener() {
        return listener;
    }

    /**
     * Checks if this listener is bound and accepting connections.
     *
     * @return True if the socket is bound, open and not shut down.
     */
    public boolean isListening() {
        ServerSocket socket = listener;
        return !serverShutdown && socket != null && socket.isBound() && !socket.isClosed();
    }

    /**
     * Checks if this listener has not yet tried to bind.
     *
     * @return True until {@link #bind()} or {@link #listen()} binds the socket or gives up.
     */
    public boolean isPending() {
        return !finished && listener == null;
    }

    /**
     * Gets the port number this listener is configured to use.
     *
     * @return The port number.
     */
    public int getPort() {
        return port;
    }

    /**
     * Gets the number of currently active threads in this listener's thread pool.
     *
     * @return The number of active threads.
     */
    public int getActiveThreads() {
        return executor.getActiveCount();
    }

    // Additional thread pool stats for health reporting

    /**
     * Gets the core number of threads for the thread pool.
     *
     * @return The core pool size.
     */
    public int getCorePoolSize() {
        return executor.getCorePoolSize();
    }

    /**
     * Gets the maximum allowed number of threads for the thread pool.
     *
     * @return The maximum pool size.
     */
    public int getMaximumPoolSize() {
        return executor.getMaximumPoolSize();
    }

    /**
     * Gets the current number of threads in the pool.
     *
     * @return The current pool size.
     */
    public int getPoolSize() {
        return executor.getPoolSize();
    }

    /**
     * Gets the largest number of threads that have ever simultaneously been in the pool.
     *
     * @return The largest pool size reached.
     */
    public int getLargestPoolSize() {
        return executor.getLargestPoolSize();
    }

    /**
     * Gets the current size of the task queue.
     * For a {@link SynchronousQueue}, this will always be 0.
     *
     * @return The number of tasks in the queue.
     */
    public int getQueueSize() {
        return executor.getQueue() != null ? executor.getQueue().size() : 0;
    }

    /**
     * Gets the approximate total number of tasks that have completed execution.
     *
     * @return The completed task count.
     */
    public long getCompletedTaskCount() {
        return executor.getCompletedTaskCount();
    }

    /**
     * Gets the approximate total number of tasks that have ever been scheduled for execution.
     *
     * @return The total task count.
     */
    public long getTaskCount() {
        return executor.getTaskCount();
    }

    /**
     * Gets the keep-alive time for idle threads in seconds.
     *
     * @return The thread keep-alive time in seconds.
     */
    public long getKeepAliveSeconds() {
        return executor.getKeepAliveTime(TimeUnit.SECONDS);
    }
}
