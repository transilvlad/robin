package com.mimecast.robin.storage;

import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Factories;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.connection.SmtpFoundation;
import com.mimecast.robin.smtp.session.Session;
import com.mimecast.robin.util.FailoverOrder;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Connection pool for LMTP deliveries with actual connection reuse.
 * <p>
 * Unlike a semaphore-based rate limiter, this pool maintains actual TCP connections
 * to the LMTP server and reuses them across multiple email deliveries. This eliminates
 * the overhead of TCP connection establishment and LHLO handshake for each email.
 * <p>
 * Pool lifecycle:
 * <ul>
 *   <li>borrow() - get an idle connection (reset and checked with RSET) or create a new one (up to maxSize)</li>
 *   <li>return() - return the connection to the idle queue</li>
 *   <li>invalidate() - close the connection without returning to pool</li>
 * </ul>
 */
public class LmtpConnectionPool {
    private static final Logger log = LogManager.getLogger(LmtpConnectionPool.class);

    /**
     * How often a borrow waiting after a refused connection checks that a borrowed one can still come back.
     */
    private static final long WAIT_SLICE_NANOS = TimeUnit.MILLISECONDS.toNanos(250);

    private final BlockingQueue<PooledLmtpConnection> idleConnections;
    private final int maxSize;
    private final long borrowTimeoutSeconds;
    private final long maxIdleTimeMs;
    private final long maxLifetimeMs;
    private final int maxMessagesPerConnection;
    private final AtomicInteger totalConnections;
    private final AtomicInteger borrowedCount;
    private final AtomicLong borrowTimeoutCount;
    private final AtomicLong invalidationCount;
    private final AtomicLong resetFailureCount;
    private final AtomicLong messageLimitRetirementCount;

    // Server configuration
    private final List<String> servers;
    private final int port;
    private final boolean tls;

    /**
     * How long a new connection may wait for the servers to accept it, all of them together, so
     * servers that are all down do not cost each delivery a timeout for every one in the list.
     */
    static final int CONNECT_BUDGET_MILLIS = SmtpFoundation.DEFAULTTIMEOUT;

    /**
     * Order of the servers for a new connection: as configured, then those that recently did not accept
     * one, so a server that is down costs one connection its timeout, not every new one.
     */
    private final FailoverOrder<String> serverOrder = new FailoverOrder<>();

    private volatile boolean closed = false;

    /**
     * Creates an LMTP connection pool.
     *
     * @param maxSize              Maximum number of connections in the pool.
     * @param borrowTimeoutSeconds Maximum time to wait when borrowing a connection.
     * @param idleTimeoutSeconds   Close idle connections after this many seconds.
     * @param maxLifetimeSeconds   Close connections after this many seconds regardless of activity.
     * @param maxMessagesPerConnection Maximum number of envelopes to send on one TCP connection before retiring it.
     * @param servers              List of LMTP server addresses.
     * @param port                 LMTP server port.
     * @param tls                  Whether to use TLS.
     */
    public LmtpConnectionPool(int maxSize, long borrowTimeoutSeconds, long idleTimeoutSeconds,
                              long maxLifetimeSeconds, int maxMessagesPerConnection, List<String> servers, int port, boolean tls) {
        this.maxSize = maxSize;
        this.borrowTimeoutSeconds = borrowTimeoutSeconds;
        this.servers = servers;
        this.port = port;
        this.tls = tls;
        this.idleConnections = new LinkedBlockingQueue<>(maxSize);
        this.totalConnections = new AtomicInteger(0);
        this.borrowedCount = new AtomicInteger(0);
        this.borrowTimeoutCount = new AtomicLong(0);
        this.invalidationCount = new AtomicLong(0);
        this.resetFailureCount = new AtomicLong(0);
        this.messageLimitRetirementCount = new AtomicLong(0);
        this.maxIdleTimeMs = idleTimeoutSeconds * 1000L;
        this.maxLifetimeMs = maxLifetimeSeconds * 1000L;
        this.maxMessagesPerConnection = Math.max(1, maxMessagesPerConnection);

        log.info("LMTP connection pool initialized: maxSize={}, borrowTimeout={}s, idleTimeout={}s, maxLifetime={}s, maxMessagesPerConnection={}, servers={}, port={}",
                maxSize, borrowTimeoutSeconds, idleTimeoutSeconds, maxLifetimeSeconds, this.maxMessagesPerConnection, servers, port);
    }

    /**
     * Borrows a connection from the pool.
     * <p>
     * First tries to get an idle connection. If none available and under max size,
     * creates a new connection. If at max size, or no server takes a new connection,
     * waits for a borrowed connection to come back, failing at once when none is borrowed.
     *
     * @param envelope The envelope to deliver (used to set up fresh session).
     * @return A pooled connection ready for use, or null if timeout/failure.
     */
    public PooledLmtpConnection borrow(MessageEnvelope envelope) {
        if (closed) {
            log.warn("Pool is closed, cannot borrow connection");
            return null;
        }

        // First, try to get an idle connection
        long deadline = borrowDeadline();
        PooledLmtpConnection pooled = tryGetIdleConnection(deadline);
        if (pooled != null) {
            prepareForReuse(pooled, envelope);
            borrowedCount.incrementAndGet();
            log.debug("Borrowed existing connection (idle={}, total={}, borrowed={})",
                    idleConnections.size(), totalConnections.get(), borrowedCount.get());
            return pooled;
        }

        // Try to create a new connection if under limit
        boolean refused = false;
        if (reservePlace()) {
            pooled = createReserved(envelope);
            if (pooled != null) {
                log.debug("Created new connection (idle={}, total={}, borrowed={})",
                        idleConnections.size(), totalConnections.get(), borrowedCount.get());
                return pooled;
            }
            // No server took a new connection, so only a borrowed one coming back can serve this delivery.
            refused = true;
            deadline = borrowDeadline(); // Connecting has a time limit of its own.
        }

        // Wait for an idle connection
        try {
            log.debug("Pool exhausted, waiting for idle connection (max={}, borrowed={})",
                    maxSize, borrowedCount.get());
            long remaining;
            while ((remaining = deadline - System.nanoTime()) > 0) {
                // With none borrowed, waiting would only delay the failure.
                if (refused && borrowedCount.get() == 0) {
                    return null;
                }
                pooled = idleConnections.poll(Math.min(remaining, WAIT_SLICE_NANOS), TimeUnit.NANOSECONDS);
                if (pooled == null) {
                    continue;
                }
                if (validateConnection(pooled) && resetWithin(pooled, deadline)) {
                    prepareForReuse(pooled, envelope);
                    borrowedCount.incrementAndGet();
                    return pooled;
                }
                closeConnection(pooled);
                // Try again with a fresh connection, unless another borrower took its place.
                if (reservePlace()) {
                    return createReserved(envelope);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Interrupted while waiting for connection");
        }

        borrowTimeoutCount.incrementAndGet();
        log.warn("Timeout waiting for LMTP connection after {}s", borrowTimeoutSeconds);
        return null;
    }

    /**
     * Returns a connection to the pool after successful use.
     * <p>
     * The connection is reset with RSET when it is next borrowed.
     *
     * @param pooled The connection to return.
     */
    public void returnConnection(PooledLmtpConnection pooled) {
        if (pooled == null) {
            return;
        }

        try {
            if (closed || !pooled.isValid()) {
                closeConnection(pooled);
                return;
            }

            if (pooled.hasReachedMessageLimit(maxMessagesPerConnection)) {
                messageLimitRetirementCount.incrementAndGet();
                log.debug("Retiring LMTP connection after {} envelopes (limit={})",
                        pooled.getDeliveredMessages(), maxMessagesPerConnection);
                closeConnection(pooled);
                return;
            }

            pooled.touch();

            // Try to return to idle queue
            if (!idleConnections.offer(pooled)) {
                log.debug("Idle queue full, closing connection");
                closeConnection(pooled);
            }
        } finally {
            // Counted as borrowed until it is idle or closed, so that a borrower waiting for it does not give up.
            borrowedCount.decrementAndGet();
        }

        log.debug("Returned connection to pool (idle={}, total={}, borrowed={})",
                idleConnections.size(), totalConnections.get(), borrowedCount.get());
    }

    /**
     * Invalidates a connection (used after delivery failure).
     * <p>
     * Closes the connection without returning it to the pool.
     *
     * @param pooled The connection to invalidate.
     */
    public void invalidate(PooledLmtpConnection pooled) {
        if (pooled == null) {
            return;
        }

        borrowedCount.decrementAndGet();
        invalidationCount.incrementAndGet();
        pooled.invalidate();
        closeConnection(pooled);

        log.debug("Invalidated connection (idle={}, total={}, borrowed={})",
                idleConnections.size(), totalConnections.get(), borrowedCount.get());
    }

    /**
     * Tries to get a valid idle connection from the queue.
     * <p>
     * Each candidate is reset with RSET before reuse, which also confirms the
     * server is still there; connections the server closed while they were idle
     * (for example after a restart) are discarded.
     *
     * @param deadline Time the borrower waits until, from {@link System#nanoTime()}.
     */
    private PooledLmtpConnection tryGetIdleConnection(long deadline) {
        PooledLmtpConnection pooled;
        while ((pooled = idleConnections.poll()) != null) {
            if (validateConnection(pooled) && resetWithin(pooled, deadline)) {
                return pooled;
            }
            closeConnection(pooled);
        }
        return null;
    }

    private long borrowDeadline() {
        return System.nanoTime() + TimeUnit.SECONDS.toNanos(borrowTimeoutSeconds);
    }

    /**
     * Resets an idle connection within half of the time the borrower has left, so connections to a server
     * that hangs never take more than that time together and leave some of it for those that answer.
     *
     * @param pooled   The idle connection.
     * @param deadline Time the borrower waits until, from {@link System#nanoTime()}.
     * @return True when the server replied 250.
     */
    private boolean resetWithin(PooledLmtpConnection pooled, long deadline) {
        Connection connection = pooled.getConnection();
        int timeout = connection.getSession().getTimeout();
        long wait = Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()) / 2);
        boolean reset = false;
        try {
            connection.setTimeout((int) Math.min(timeout, wait));
            reset = resetConnection(pooled);
            connection.setTimeout(timeout);
        } catch (IOException e) {
            log.debug("Connection closed before RSET: {}", e.getMessage());
            reset = false;
        }
        if (!reset) {
            pooled.invalidate();
        }
        return reset;
    }

    /**
     * Validates that a pooled connection is still usable.
     */
    protected boolean validateConnection(PooledLmtpConnection pooled) {
        if (!pooled.isValid() || !pooled.isConnected()) {
            return false;
        }

        if (pooled.hasReachedMessageLimit(maxMessagesPerConnection)) {
            log.debug("Connection reached envelope limit ({})", pooled.getDeliveredMessages());
            return false;
        }

        // Check idle timeout
        if (pooled.getIdleTime() > maxIdleTimeMs) {
            log.debug("Connection exceeded idle timeout ({}ms)", pooled.getIdleTime());
            return false;
        }

        // Check max lifetime
        if (pooled.getAge() > maxLifetimeMs) {
            log.debug("Connection exceeded max lifetime ({}ms)", pooled.getAge());
            return false;
        }

        return true;
    }

    /**
     * Takes a place in the pool for a new connection, if it has room for one.
     * <p>The place is taken before connecting, so that borrowers arriving together do not exceed the pool size.
     *
     * @return True when a place was taken.
     */
    private boolean reservePlace() {
        int total;
        do {
            total = totalConnections.get();
            if (total >= maxSize) {
                return false;
            }
        } while (!totalConnections.compareAndSet(total, total + 1));
        return true;
    }

    /**
     * Creates a borrowed connection in the place taken for it, giving the place back when no server takes it.
     *
     * @param envelope The envelope to deliver.
     * @return A pooled connection, or null when none could be created.
     */
    private PooledLmtpConnection createReserved(MessageEnvelope envelope) {
        PooledLmtpConnection pooled = createNewConnection(envelope);
        if (pooled == null) {
            totalConnections.decrementAndGet();
        } else {
            borrowedCount.incrementAndGet();
        }
        return pooled;
    }

    /**
     * Creates a new LMTP connection.
     */
    protected PooledLmtpConnection createNewConnection(MessageEnvelope envelope) {
        List<String> order = serverOrder.order(servers);
        Connection connection = null;
        try {
            // Create session for LMTP
            Session session = Factories.getSession()
                    .setMx(order)
                    .setConnectTimeout(FailoverOrder.connectTimeout(CONNECT_BUDGET_MILLIS, order.size()))
                    .setPort(port)
                    .setTlsRequired(tls)
                    .setLhlo(Config.getServer().getHostname());

            // Add envelope
            session.addEnvelope(envelope);

            // Create and connect
            connection = new Connection(session);
            try {
                connection.connect();
            } catch (IOException e) {
                order.forEach(serverOrder::failed);
                throw e;
            }
            // Servers before the one that accepted did not.
            order.subList(0, Math.max(0, order.indexOf(connection.getServer()))).forEach(serverOrder::failed);

            // Do LHLO handshake
            LmtpBehaviour behaviour = new LmtpBehaviour();
            if (!behaviour.lhlo(connection)) {
                log.error("LHLO handshake failed for new connection");
                connection.close();
                return null;
            }
            try {
                if (!behaviour.startTls(connection)) {
                    throw new IOException("LHLO refused after STARTTLS");
                }
            } catch (IOException e) {
                // Another server of the pool may have its TLS in order.
                serverOrder.failed(connection.getServer());
                throw e;
            }

            String serverKey = connection.getServer() + ":" + port;
            PooledLmtpConnection pooled = new PooledLmtpConnection(connection, serverKey);
            log.debug("Created new LMTP connection to {}", serverKey);
            return pooled;

        } catch (Exception e) {
            log.error("Failed to create LMTP connection to {} on port {}: {}", order, port, e.getMessage());
            if (connection != null) {
                connection.close();
            }
            return null;
        }
    }

    /**
     * Prepares a borrowed connection for reuse with a new envelope.
     */
    protected void prepareForReuse(PooledLmtpConnection pooled, MessageEnvelope envelope) {
        Session session = pooled.getSession();
        // Clear old envelopes and add new one
        session.getEnvelopes().clear();
        session.addEnvelope(envelope);
        // Clear old transaction list for clean logging
        session.getSessionTransactionList().getEnvelopes().clear();
        pooled.touch();
    }

    /**
     * Sends RSET to reset the connection state and confirm the server still answers.
     *
     * @return True when the server replied 250.
     */
    protected boolean resetConnection(PooledLmtpConnection pooled) {
        try {
            Connection connection = pooled.getConnection();
            connection.write("RSET");
            String reply = connection.read("250");
            if (reply.startsWith("250")) {
                return true;
            }
            resetFailureCount.incrementAndGet();
            log.debug("RSET not accepted, discarding connection: {}", reply.isBlank() ? "connection closed" : reply.trim());
            return false;
        } catch (IOException e) {
            resetFailureCount.incrementAndGet();
            log.debug("RSET failed: {}", e.getMessage());
            return false;
        }
    }

    /**
     * Closes a pooled connection and decrements counter.
     * <p>A connection still valid is sent QUIT first, which nobody waits for: a server that hangs would
     * hold a delivery for the read timeout.
     */
    protected void closeConnection(PooledLmtpConnection pooled) {
        totalConnections.decrementAndGet();
        if (pooled.isValid() && pooled.isConnected()) {
            Thread.ofVirtual().start(() -> {
                new LmtpBehaviour().quit(pooled.getConnection());
                pooled.close();
            });
        } else {
            pooled.close();
        }
    }

    /**
     * Closes all connections and shuts down the pool.
     */
    public void close() {
        closed = true;

        PooledLmtpConnection pooled;
        while ((pooled = idleConnections.poll()) != null) {
            pooled.close();
            totalConnections.decrementAndGet();
        }

        log.info("LMTP connection pool closed");
    }

    /**
     * Gets the number of currently idle connections.
     *
     * @return Idle connection count.
     */
    public int getIdleCount() {
        return idleConnections.size();
    }

    /**
     * Gets the total number of connections (idle + borrowed).
     *
     * @return Total connection count.
     */
    public int getTotalConnections() {
        return totalConnections.get();
    }

    /**
     * Gets the number of currently borrowed connections.
     *
     * @return Borrowed connection count.
     */
    public int getBorrowedCount() {
        return borrowedCount.get();
    }

    /**
     * Gets the configured pool size.
     *
     * @return Maximum number of connections.
     */
    public int getPoolSize() {
        return maxSize;
    }

    /**
     * Gets the current number of available permits (for backward compatibility).
     *
     * @return Number of available connections (maxSize - borrowed).
     */
    public int getAvailablePermits() {
        return maxSize - borrowedCount.get();
    }

    /**
     * Gets the current number of active connections (for backward compatibility).
     *
     * @return Number of borrowed connections.
     */
    public int getActiveConnections() {
        return borrowedCount.get();
    }

    /**
     * Gets the number of LMTP pool borrow timeouts.
     *
     * @return Borrow timeout count.
     */
    public long getBorrowTimeoutCount() {
        return borrowTimeoutCount.get();
    }

    /**
     * Gets the number of LMTP pool invalidations.
     *
     * @return Invalidation count.
     */
    public long getInvalidationCount() {
        return invalidationCount.get();
    }

    /**
     * Gets the number of RSET failures seen while returning pooled connections.
     *
     * @return Reset failure count.
     */
    public long getResetFailureCount() {
        return resetFailureCount.get();
    }

    /**
     * Gets the number of pooled connections retired because they reached the envelope cap.
     *
     * @return Retirement count.
     */
    public long getMessageLimitRetirementCount() {
        return messageLimitRetirementCount.get();
    }

    /**
     * Gets the configured maximum number of envelopes per connection.
     *
     * @return Per-connection envelope cap.
     */
    public int getMaxMessagesPerConnection() {
        return maxMessagesPerConnection;
    }

    /**
     * Wrapper for a pooled LMTP connection with lifecycle tracking.
     * <p>
     * Tracks connection age, idle time, and validity for pool management.
     */
    public static class PooledLmtpConnection {
        private final Connection connection;
        private final String serverKey;
        private final long createdAt;
        private long lastUsedAt;
        private long deliveredMessages = 0;
        private boolean valid = true;

        /**
         * Creates a pooled connection wrapper.
         *
         * @param connection The underlying SMTP connection.
         * @param serverKey  Server identifier (host:port).
         */
        PooledLmtpConnection(Connection connection, String serverKey) {
            this.connection = connection;
            this.serverKey = serverKey;
            this.createdAt = System.currentTimeMillis();
            this.lastUsedAt = createdAt;
        }

        /**
         * Gets the underlying connection.
         *
         * @return The connection.
         */
        public Connection getConnection() {
            return connection;
        }

        /**
         * Gets the session from the connection.
         *
         * @return The session.
         */
        public Session getSession() {
            return connection.getSession();
        }

        /**
         * Gets the server key.
         *
         * @return Server identifier.
         */
        public String getServerKey() {
            return serverKey;
        }

        /**
         * Updates the last used timestamp.
         */
        void touch() {
            lastUsedAt = System.currentTimeMillis();
        }

        /**
         * Records one more envelope processed on this connection.
         */
        public void recordDeliveredMessage() {
            deliveredMessages++;
            touch();
        }

        /**
         * Marks the connection as invalid.
         */
        void invalidate() {
            valid = false;
        }

        /**
         * Checks if the connection is still valid.
         *
         * @return True if valid.
         */
        boolean isValid() {
            return valid;
        }

        /**
         * Checks if the underlying socket is connected.
         *
         * @return True if connected.
         */
        boolean isConnected() {
            return connection.isConnected();
        }

        /**
         * Gets the time since last use.
         *
         * @return Idle time in milliseconds.
         */
        long getIdleTime() {
            return System.currentTimeMillis() - lastUsedAt;
        }

        /**
         * Gets the connection age.
         *
         * @return Age in milliseconds.
         */
        long getAge() {
            return System.currentTimeMillis() - createdAt;
        }

        public long getDeliveredMessages() {
            return deliveredMessages;
        }

        boolean hasReachedMessageLimit(int maxMessagesPerConnection) {
            return deliveredMessages >= Math.max(1, maxMessagesPerConnection);
        }

        /**
         * Closes the underlying connection.
         */
        void close() {
            connection.close();
        }
    }
}
