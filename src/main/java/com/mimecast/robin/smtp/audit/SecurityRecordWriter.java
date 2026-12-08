package com.mimecast.robin.smtp.audit;

import com.mimecast.robin.config.server.SecurityRecordConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.metrics.SmtpMetrics;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Writes per-message security records according to the configured failure action.
 * <p>{@code continue} records the final outcome asynchronously through a bounded buffer.
 * {@code defer} and {@code reject} also write a {@code processing} row synchronously before
 * scanners and delivery run, and refuse the message if that write fails.
 */
public final class SecurityRecordWriter {
    private static final Logger log = LogManager.getLogger(SecurityRecordWriter.class);
    private static final int BUFFER_CAPACITY = 1024;
    private static final int BATCH_SIZE = 64;
    private static final long POLL_MILLIS = 250;
    private static final long RETRY_DELAY_MILLIS = 1000;
    private static final long MAINTENANCE_INTERVAL_NANOS = TimeUnit.HOURS.toNanos(1);
    private static final long MAINTENANCE_RETRY_NANOS = TimeUnit.MINUTES.toNanos(5);
    private static final long DROP_LOG_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);
    private static final Object LOCK = new Object();
    private static volatile SecurityRecordWriter instance;
    private static boolean closed;

    private final SecurityRecordSink sink;
    private final long shutdownWaitMillis;
    private final BlockingQueue<SecurityRecordOperation> queue = new ArrayBlockingQueue<>(BUFFER_CAPACITY);
    private final AtomicLong droppedSinceLog = new AtomicLong();
    private final AtomicLong lastDropLog = new AtomicLong(System.nanoTime() - DROP_LOG_INTERVAL_NANOS);
    private final Thread worker;
    private volatile boolean stopping;

    private SecurityRecordWriter(SecurityRecordSink sink, long shutdownWaitMillis) {
        this.sink = sink;
        this.shutdownWaitMillis = shutdownWaitMillis;
        worker = new Thread(this::run, "robin-security-record-writer");
        worker.setDaemon(true);
        worker.start();
    }

    /**
     * Validates configuration at startup and, when enabled, starts the writer.
     */
    public static void start() {
        SecurityRecordConfig config = Config.getServer().getSecurityRecord();
        config.validate();
        if (config.isEnabled()) {
            writer(config);
            log.info("Security records enabled (onFailure={})", config.getOnFailure());
        }
    }

    /**
     * Starts the record for a received message before scanners and delivery run.
     *
     * @return false when the message was refused because a required record could not be written.
     */
    public static boolean begin(Connection connection, MessageEnvelope envelope, String protocol) throws IOException {
        SecurityRecordConfig config = Config.getServer().getSecurityRecord();
        if (!config.isEnabled()) return true;

        String action = "defer";
        try {
            action = config.getOnFailure();
            SecurityRecord record = SecurityRecord.pending(connection.getSession(), envelope, protocol);
            if (!action.equals("continue")) {
                writer(config).sink.persist(List.of(
                        new SecurityRecordOperation(SecurityRecordOperation.Type.INSERT, record)));
            }
            connection.setPendingSecurityRecord(record);
            return true;
        } catch (SQLException | RuntimeException failure) {
            return refuse(connection, envelope, action, failure);
        }
    }

    /**
     * Queues the final outcome. Never throws: the SMTP reply has already been sent.
     */
    public static void complete(
            Connection connection,
            MessageEnvelope envelope,
            String protocol,
            String outcome,
            boolean processed,
            int smtpStatus,
            long bytes,
            long durationMillis) {
        SecurityRecord pending = connection.getPendingSecurityRecord();
        if (pending == null) return;
        connection.setPendingSecurityRecord(null);

        try {
            SecurityRecord completed = pending.complete(connection.getSession(), envelope, protocol,
                    resolveOutcome(outcome, processed, smtpStatus), smtpStatus == 0 ? null : smtpStatus,
                    bytes, durationMillis);
            writer(Config.getServer().getSecurityRecord()).enqueue(
                    new SecurityRecordOperation(SecurityRecordOperation.Type.COMPLETE, completed));
        } catch (RuntimeException failure) {
            SmtpMetrics.incrementSecurityRecordDropped(1);
            log.warn("Unable to queue security record {}: {}", pending.recordId(), failure.getMessage());
        }
    }

    private static String resolveOutcome(String success, boolean processed, int status) {
        if (status >= 500) return "perm_rejected";
        if (status >= 400) return "temp_rejected";
        if (!processed) return "failed";
        return success;
    }

    private static boolean refuse(
            Connection connection, MessageEnvelope envelope, String action, Exception failure) throws IOException {
        SmtpMetrics.incrementSecurityRecordFailure();
        log.error("Unable to start security record (onFailure={}): {}", action, failure.getMessage());
        envelope.addScanResult(Map.of(
                "scanner", "security_record",
                "state", "failed",
                "action", action.equals("continue") ? "none" : action,
                "handling", action.equals("continue") ? "continued_without_record"
                        : action.equals("reject") ? "rejected" : "deferred"));
        if (action.equals("continue")) return true;

        if (!connection.isSmtpResponseSent()) {
            connection.write(action.equals("reject")
                    ? "550 5.3.0 Message rejected because it could not be recorded"
                    : "451 4.3.0 Message temporarily deferred because it could not be recorded");
            connection.markSmtpResponseSent();
        }
        return false;
    }

    private static SecurityRecordWriter writer(SecurityRecordConfig config) {
        SecurityRecordWriter current = instance;
        if (current != null) return current;
        synchronized (LOCK) {
            if (closed) throw new IllegalStateException("security record writer is shut down");
            if (instance == null) {
                SecurityRecordConfig.PgsqlConfig pgsql = config.getPgsql();
                instance = new SecurityRecordWriter(new PostgresSecurityRecordSink(pgsql),
                        pgsql.getWriteTimeoutMillis() * 2L);
            }
            return instance;
        }
    }

    private void enqueue(SecurityRecordOperation operation) {
        if (!queue.offer(operation)) dropped(1, "buffer full");
    }

    private void dropped(int count, String reason) {
        SmtpMetrics.incrementSecurityRecordDropped(count);
        long total = droppedSinceLog.addAndGet(count);
        long now = System.nanoTime();
        long last = lastDropLog.get();
        if (now - last >= DROP_LOG_INTERVAL_NANOS && lastDropLog.compareAndSet(last, now)) {
            droppedSinceLog.addAndGet(-total);
            log.warn("Dropped {} security record operations ({})", total, reason);
        }
    }

    private void run() {
        long nextMaintenance = System.nanoTime();
        List<SecurityRecordOperation> batch = new ArrayList<>(BATCH_SIZE);
        while (!stopping || !queue.isEmpty()) {
            if (!stopping && System.nanoTime() - nextMaintenance >= 0) {
                nextMaintenance = System.nanoTime() + (maintain() ? MAINTENANCE_INTERVAL_NANOS : MAINTENANCE_RETRY_NANOS);
            }
            try {
                SecurityRecordOperation first = queue.poll(POLL_MILLIS, TimeUnit.MILLISECONDS);
                if (first == null) continue;
                batch.clear();
                batch.add(first);
                queue.drainTo(batch, BATCH_SIZE - 1);
                persist(batch);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                log.warn("Security record writer interrupted; {} operations not written", queue.size());
                return;
            } catch (RuntimeException unexpected) {
                log.error("Security record writer error: {}", unexpected.getMessage(), unexpected);
            }
        }
    }

    private void persist(List<SecurityRecordOperation> batch) throws InterruptedException {
        try {
            sink.persist(batch);
            return;
        } catch (SQLException | RuntimeException failure) {
            if (stopping) {
                dropped(batch.size(), failure.getMessage());
                return;
            }
            log.debug("Security record write failed; retrying once: {}", failure.getMessage());
        }
        Thread.sleep(RETRY_DELAY_MILLIS);
        try {
            sink.persist(batch);
        } catch (SQLException | RuntimeException failure) {
            dropped(batch.size(), failure.getMessage());
        }
    }

    private boolean maintain() {
        try {
            sink.maintain();
            return true;
        } catch (SQLException | RuntimeException failure) {
            log.warn("Security record maintenance failed: {}", failure.getMessage());
            return false;
        }
    }

    /**
     * Flushes buffered records and stops the writer. Later records are not written.
     */
    public static void close() {
        SecurityRecordWriter current;
        synchronized (LOCK) {
            current = instance;
            instance = null;
            closed = true;
        }
        if (current == null) return;
        current.stopping = true;
        try {
            current.worker.join(Math.max(1000, current.shutdownWaitMillis));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        int remaining = current.queue.size();
        if (remaining > 0) {
            SmtpMetrics.incrementSecurityRecordDropped(remaining);
            log.warn("Dropping {} buffered security record operations during shutdown", remaining);
        }
    }

    static void setSinkForTests(SecurityRecordSink sink) {
        close();
        synchronized (LOCK) {
            closed = false;
            if (sink != null) instance = new SecurityRecordWriter(sink, 2000);
        }
    }
}