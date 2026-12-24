package com.mimecast.robin.queue;

import com.mimecast.robin.main.Config;
import com.mimecast.robin.queue.metrics.QueueMetrics;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Queue runtime that continuously dispatches ready work and periodically releases expired claims.
 */
public class RelayQueueService {
    private static final Logger log = LogManager.getLogger(RelayQueueService.class);

    private static final int START_DELAY_SECONDS = Math.toIntExact(
            Config.getServer().getQueue().getLongProperty("startDelaySeconds", 10L)
    );
    private static final int HOUSEKEEPING_INTERVAL_SECONDS = Math.toIntExact(
            Config.getServer().getQueue().getLongProperty("housekeepingIntervalSeconds", 30L)
    );
    private static final boolean FILE_SWEEP = QueueFileSweep.isEnabled();
    private static final int MAX_CLAIM_BATCH = Math.toIntExact(
            Config.getServer().getQueue().getLongProperty("maxClaimBatch", 10L)
    );
    private static final int WORKER_THREADS = Math.toIntExact(
            Config.getServer().getQueue().getLongProperty("workerThreads", (long) Math.max(2, Math.min(8, MAX_CLAIM_BATCH)))
    );
    private static final int MAX_IN_FLIGHT = Math.toIntExact(
            Config.getServer().getQueue().getLongProperty("maxInFlight", (long) WORKER_THREADS)
    );
    private static final int CLAIM_TIMEOUT_SECONDS = Math.toIntExact(
            Config.getServer().getQueue().getLongProperty("claimTimeoutSeconds", 300L)
    );
    private static final long MAX_DELIVERY_SECONDS = Config.getServer().getQueueMaxDeliverySeconds();
    private static final long SHUTDOWN_GRACE_SECONDS =
            Config.getServer().getQueue().getLongProperty("shutdownGraceSeconds", 5L);
    private static final long DISPATCHER_STOP_SECONDS = 10L;
    // How long other nodes' rows wait with no live claim by their node before a warning names them.
    static final long IDLE_OWNER_SECONDS = 900L;
    // How often housekeeping counts the queue's rows by node and checks its node ID, which reads
    // the whole table every node shares.
    static final long QUEUE_REPORT_INTERVAL_SECONDS = 300L;
    // At least 1 ms: the wait after an error doubles from the longest idle wait, and 0 would never grow.
    private static final long DISPATCH_IDLE_MIN_MILLIS = Math.max(1L, Config.getServer().getQueue().getLongProperty("dispatchIdleMinMillis", 5L));
    private static final long DISPATCH_IDLE_MAX_MILLIS = Math.max(1L, Config.getServer().getQueue().getLongProperty("dispatchIdleMaxMillis", 250L));
    // Longest wait after dispatcher errors in a row.
    static final long DISPATCH_ERROR_MAX_MILLIS = 5000L;
    private static final int OUTCOME_BATCH_SIZE = Math.toIntExact(
            Config.getServer().getQueue().getLongProperty("outcomeBatchSize", (long) Math.max(1, WORKER_THREADS))
    );
    private static final long OUTCOME_FLUSH_MILLIS = Config.getServer().getQueue().getLongProperty("outcomeFlushMillis", 5L);
    // Failed flushes in a row after which outcomes are committed one at a time, and failed commits
    // of one outcome alone, while others commit, after which it is set aside.
    static final int OUTCOME_COMMIT_ATTEMPTS = 3;
    // How long an outcome must keep failing alone before it is set aside, so a fault that passes,
    // as a lock held on its row, does not have its item delivered again.
    static final long OUTCOME_SET_ASIDE_MILLIS = 60_000L;

    private static volatile ScheduledExecutorService scheduler;
    private static volatile ExecutorService dispatcherExecutor;
    private static volatile ThreadPoolExecutor workerExecutor;
    private static volatile ExecutorCompletionService<RelayQueueWorkResult> completionService;
    private static volatile PersistentQueue<RelaySession> queue;
    private static final String CONSUMER_ID = "robin-" + UUID.randomUUID();
    private static final long CLAIM_RENEW_CHECK_MILLIS = 1000L;
    // Deliveries handed to the workers, by UID; the worker removes its own entry when it returns.
    private static final Map<String, Delivery> DELIVERING = new ConcurrentHashMap<>();
    private static volatile boolean running;
    private static volatile long drainUntilMillis = 0L;
    private static DestinationConcurrency destinations;

    private static volatile long lastDispatchEpochSeconds = 0L;
    private static volatile long lastHousekeepingEpochSeconds = 0L;
    private static volatile long nextHousekeepingEpochSeconds = 0L;
    private static volatile long nextFileSweepEpochSeconds = 0L;
    private static volatile long nextDeadPurgeEpochSeconds = 0L;
    private static volatile long nextQueueReportEpochSeconds = 0L;
    private static volatile long currentDispatchIdleMillis = DISPATCH_IDLE_MIN_MILLIS;
    private static volatile int currentOutcomeQueueDepth = 0;
    private static volatile int currentInFlight = 0;
    private static volatile int lastMutationBatchSize = 0;
    // Warning last logged about this node's missing node ID, so each is logged once.
    private static volatile String missingNodeIdWarning;
    // Nodes last warned of for rows no node claims, so each set of them is warned of once.
    private static volatile Set<String> idleOwnersWarned = Set.of();
    private static volatile long lastMutationCommitDurationMillis = 0L;

    public static synchronized void run() {
        if (scheduler != null) {
            return;
        }

        RetryScheduler.validateConfiguration();
        destinations = DestinationConcurrency.fromConfig(WORKER_THREADS, MAX_DELIVERY_SECONDS);
        queue = PersistentQueue.getInstance();
        checkNodeId(queue);
        workerExecutor = new ThreadPoolExecutor(
                WORKER_THREADS,
                WORKER_THREADS,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(Math.max(1, MAX_IN_FLIGHT)),
                new ThreadPoolExecutor.AbortPolicy()
        );
        completionService = new ExecutorCompletionService<>(workerExecutor);
        scheduler = Executors.newSingleThreadScheduledExecutor();
        dispatcherExecutor = Executors.newSingleThreadExecutor();
        running = true;

        log.info("RelayQueueService starting: startDelaySeconds={}, housekeepingIntervalSeconds={}, initialQueueSize={}, maxClaimBatch={}, workerThreads={}, maxInFlight={}, outcomeBatchSize={}, outcomeFlushMillis={}",
                START_DELAY_SECONDS, HOUSEKEEPING_INTERVAL_SECONDS, queue.size(), MAX_CLAIM_BATCH, WORKER_THREADS, MAX_IN_FLIGHT,
                OUTCOME_BATCH_SIZE, OUTCOME_FLUSH_MILLIS);
        log.info("Destination concurrency: {}", destinations.settings());
        QueueFileSweep.logSetting();

        Runnable housekeepingTask = () -> {
            long started = Instant.now().getEpochSecond();
            lastHousekeepingEpochSeconds = started;
            nextHousekeepingEpochSeconds = started + HOUSEKEEPING_INTERVAL_SECONDS;
            releaseExpiredClaims(queue, started);
            // Recorded even when storage checks fail, when the counts matter most.
            if (queueReportDue(started)) {
                reportQueue(queue);
            }
            // Hourly, and even when storage is short of space, which it frees.
            long now = Instant.now().getEpochSecond();
            if (FILE_SWEEP && now >= nextFileSweepEpochSeconds) {
                nextFileSweepEpochSeconds = now + QueueFileSweep.INTERVAL.toSeconds();
                try {
                    QueueFileSweep.sweep(queue, Instant.ofEpochSecond(now));
                } catch (Exception e) {
                    log.error("Queue folder not swept: {}", e.getMessage(), e);
                }
            }
            if (now >= nextDeadPurgeEpochSeconds) {
                nextDeadPurgeEpochSeconds = now + QueueDeadRetention.INTERVAL.toSeconds();
                try {
                    QueueDeadRetention.purge(queue, now, QueueDeadRetention.days());
                } catch (Exception e) {
                    log.error("Dead queue items not removed: {}", e.getMessage(), e);
                }
            }
        };

        nextHousekeepingEpochSeconds = Instant.now().getEpochSecond() + START_DELAY_SECONDS;
        scheduler.scheduleAtFixedRate(housekeepingTask, START_DELAY_SECONDS, HOUSEKEEPING_INTERVAL_SECONDS, TimeUnit.SECONDS);
        dispatcherExecutor.submit(RelayQueueService::runDispatchLoop);

        // Stops deliveries alongside the server's own shutdown, which closes the queue once open
        // SMTP sessions, whose mail still goes into it, have ended.
        Runtime.getRuntime().addShutdownHook(new Thread(RelayQueueService::stopDeliveries));
    }

    /**
     * Dispatcher entry point.
     *
     * <p>Wraps the dispatch loop so its termination is always logged.
     * A task submitted to an executor swallows any throwable into its future,
     * so without this the loop could stop with no trace in the logs.
     */
    @SuppressWarnings("java:S1181") // Throwable is logged and rethrown so Errors are not lost in the task future.
    private static void runDispatchLoop() {
        long startAtMillis = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(START_DELAY_SECONDS);
        while (running && System.currentTimeMillis() < startAtMillis) {
            sleepQuietly(DISPATCH_IDLE_MAX_MILLIS);
        }
        try {
            dispatchLoop();
            log.info("RelayQueueService dispatcher stopped: running={}, interrupted={}",
                    running, Thread.currentThread().isInterrupted());
        } catch (Throwable e) {
            log.fatal("RelayQueueService dispatcher terminated: {}", e.getMessage(), e);
            throw e;
        }
    }

    private static void dispatchLoop() {
        RelayDequeue dequeue = new RelayDequeue(queue);
        QueueMutationBatch.Builder<RelaySession> mutationBuilder = QueueMutationBatch.builder();
        List<PendingCleanup> pendingCleanupPaths = new ArrayList<>();
        CommitFailures commitFailures = new CommitFailures();
        DispatchErrors errors = new DispatchErrors();
        int runningTasks = 0;
        long oldestPendingOutcomeMillis = 0L;
        long lastClaimRenewMillis = 0L;
        long idleBackoffMillis = DISPATCH_IDLE_MIN_MILLIS;
        boolean stopped = false;

        // Once stopped, nothing more is claimed and no delivery starts, but running deliveries are
        // waited for until the shutdown grace ends, so their outcomes are committed.
        while (!Thread.currentThread().isInterrupted()
                && (running || (runningTasks > 0 && System.currentTimeMillis() < drainUntilMillis))) {
            try {
                boolean progress = false;
                long nowMillis = System.currentTimeMillis();

                if (!running && !stopped) {
                    stopped = true;
                    stopUnstarted(queue, workerExecutor, Instant.now().getEpochSecond());
                }

                while (runningTasks > 0) {
                    Future<RelayQueueWorkResult> future = completionService.poll();
                    if (future == null) {
                        break;
                    }
                    runningTasks--;
                    RelayQueueWorkResult result = future.get();
                    progress |= collectResult(mutationBuilder, pendingCleanupPaths, result, nowMillis);
                    currentOutcomeQueueDepth = mutationBuilder.size();
                }

                if (shouldFlush(mutationBuilder, oldestPendingOutcomeMillis, runningTasks, nowMillis)) {
                    if (flushMutations(queue, mutationBuilder, pendingCleanupPaths, commitFailures)) {
                        oldestPendingOutcomeMillis = 0L;
                        progress = true;
                    }
                } else if (!mutationBuilder.isEmpty() && oldestPendingOutcomeMillis == 0L) {
                    oldestPendingOutcomeMillis = nowMillis;
                }

                if (nowMillis - lastClaimRenewMillis >= CLAIM_RENEW_CHECK_MILLIS) {
                    lastClaimRenewMillis = nowMillis;
                    renewClaims(queue, mutationBuilder.previewMutations(), Instant.now().getEpochSecond());
                }

                int inFlight = runningTasks + mutationBuilder.size();
                currentInFlight = inFlight;
                int claimBudget = running ? calculateClaimBudget(MAX_CLAIM_BATCH, MAX_IN_FLIGHT, inFlight) : 0;
                if (claimBudget > 0) {
                    long now = Instant.now().getEpochSecond();
                    long claimUntil = now + CLAIM_TIMEOUT_SECONDS;
                    List<QueueItem<RelaySession>> claimedItems = queue.claimReady(claimBudget, now, CONSUMER_ID, claimUntil);
                    if (!claimedItems.isEmpty()) {
                        lastDispatchEpochSeconds = now;
                        for (QueueItem<RelaySession> item : claimedItems) {
                            // One item failing here leaves the rest of the batch to be dispatched.
                            try {
                                var immediate = dispatchClaimedItem(completionService, destinations, dequeue,
                                        item, now, RetryScheduler.getMaxAgeSeconds());
                                if (immediate.isPresent()) {
                                    collectResult(mutationBuilder, pendingCleanupPaths, immediate.get(), nowMillis);
                                } else {
                                    runningTasks++;
                                }
                            } catch (RuntimeException e) {
                                log.error("Queue item not dispatched, tried again once its claim expires: uid={}",
                                        item.getUid(), e);
                            }
                        }
                        currentOutcomeQueueDepth = mutationBuilder.size();
                        currentInFlight = runningTasks + mutationBuilder.size();
                        progress = true;
                    }
                }

                if (commitFailures.takeFailed()) {
                    // Logged by the commit; tried again no sooner than a claim that fails is.
                    currentDispatchIdleMillis = errors.backoff();
                    sleepQuietly(currentDispatchIdleMillis);
                    continue;
                }
                errors.succeeded();
                if (progress) {
                    idleBackoffMillis = DISPATCH_IDLE_MIN_MILLIS;
                    currentDispatchIdleMillis = idleBackoffMillis;
                    if (!mutationBuilder.isEmpty() && oldestPendingOutcomeMillis == 0L) {
                        oldestPendingOutcomeMillis = System.currentTimeMillis();
                    }
                    continue;
                }

                currentDispatchIdleMillis = idleBackoffMillis;
                sleepQuietly(idleBackoffMillis);
                idleBackoffMillis = Math.min(DISPATCH_IDLE_MAX_MILLIS, Math.max(DISPATCH_IDLE_MIN_MILLIS, idleBackoffMillis * 2));
            } catch (Exception e) {
                currentDispatchIdleMillis = errors.failed(e);
                sleepQuietly(currentDispatchIdleMillis);
            }
        }

        // Also when the grace ended before the loop saw the node stop.
        stopUnstarted(queue, workerExecutor, Instant.now().getEpochSecond());
        runningTasks = collectFinished(completionService, runningTasks, mutationBuilder, pendingCleanupPaths);
        flushMutations(queue, mutationBuilder, pendingCleanupPaths, commitFailures);
        releaseClaims(queue, Instant.now().getEpochSecond());
        // A delivery that finished after the first collection was no longer running when claims were released.
        collectFinished(completionService, runningTasks, mutationBuilder, pendingCleanupPaths);
        flushMutations(queue, mutationBuilder, pendingCleanupPaths, commitFailures);
    }

    /**
     * Collects the outcomes of deliveries that have finished, without waiting for the others.
     *
     * @return The number of deliveries still running.
     */
    private static int collectFinished(ExecutorCompletionService<RelayQueueWorkResult> completion, int runningTasks,
                                       QueueMutationBatch.Builder<RelaySession> mutationBuilder,
                                       List<PendingCleanup> pendingCleanupPaths) {
        Future<RelayQueueWorkResult> future;
        while (runningTasks > 0 && (future = completion.poll()) != null) {
            runningTasks--;
            try {
                collectResult(mutationBuilder, pendingCleanupPaths, future.get(), System.currentTimeMillis());
            } catch (Exception e) {
                log.error("RelayQueueService dispatcher error: {}", e.getMessage(), e);
            }
        }
        return runningTasks;
    }

    static Optional<RelayQueueWorkResult> dispatchClaimedItem(
            ExecutorCompletionService<RelayQueueWorkResult> completion, DestinationConcurrency limits,
            RelayDequeue dequeue, QueueItem<RelaySession> item, long now, long maximumAge) {
        boolean expired = DestinationConcurrency.isExpired(item, now, maximumAge);
        var suspension = limits.suspension(item, now, maximumAge);
        if (suspension.isPresent()) {
            // Counted as a failed attempt without trying it; no network work, so done here.
            QueueMetrics.incrementSuspendedDelivery();
            try (var context = QueueLogContext.enter(item)) {
                log.debug("Suspending delivery to a destination that is not responding: uid={}", item.getUid());
                return Optional.of(dequeue.suspendClaimedItem(item, now, suspension.get()));
            }
        }
        var lease = limits.tryAcquire(item, now, maximumAge);
        if (lease.isEmpty()) {
            String reason = limits.deferReason(item);
            log.debug("Deferring queue destination ({}): uid={}", reason, item.getUid());
            return Optional.of(new RelayQueueWorkResult(limits.defer(item, now, maximumAge, reason),
                    List.of(), List.of()));
        }
        Delivery delivery = new Delivery(item, now);
        DELIVERING.put(item.getUid(), delivery);
        try {
            completion.submit(() -> {
                try (var context = QueueLogContext.enter(item); var acquired = lease.orElseThrow()) {
                    long begun = Instant.now().getEpochSecond();
                    if (!delivery.begin(begun)) {
                        return null; // The node is stopping, or it waited too long, and its claim is given up or ended.
                    }
                    acquired.begin(begun);
                    if (expired) {
                        return dequeue.expireClaimedItem(item);
                    }
                    acquired.listen(item);
                    limitDelivery(item, begun);
                    RelayQueueWorkResult result = dequeue.processClaimedItem(item, Instant.now().getEpochSecond());
                    acquired.record(result, Instant.now().getEpochSecond());
                    return result;
                } catch (RuntimeException e) {
                    // Not thrown to the dispatcher, which backs off on errors as for a queue that fails.
                    log.error("Queue delivery failed, tried again once its claim expires: uid={}", item.getUid(), e);
                    return null;
                } finally {
                    DELIVERING.remove(item.getUid(), delivery);
                }
            });
            return Optional.empty();
        } catch (RejectedExecutionException e) {
            DELIVERING.remove(item.getUid(), delivery);
            lease.orElseThrow().close();
            log.error("Queue worker submission rejected: uid={}", item.getUid(), e);
            if (expired) {
                try (var context = QueueLogContext.enter(item)) {
                    return Optional.of(dequeue.expireClaimedItem(item));
                }
            }
            return Optional.of(new RelayQueueWorkResult(limits.defer(item, now, maximumAge,
                    "Queue worker capacity unavailable"), List.of(), List.of()));
        }
    }

    /**
     * Has an SMTP delivery's connection closed once it has run {@code queue.maxDeliverySeconds},
     * when its claim stops being extended, so a server answering a byte at a time, or one that
     * stops reading the message, does not hold the worker after the item may be claimed again.
     */
    static void limitDelivery(QueueItem<RelaySession> item, long begunEpochSeconds) {
        if (item.getPayload() != null && item.getPayload().getSession() != null) {
            item.getPayload().getSession().setDeadlineEpochMillis(
                    TimeUnit.SECONDS.toMillis(begunEpochSeconds + MAX_DELIVERY_SECONDS));
        }
    }

    /**
     * Releases expired claims during housekeeping, then checks the storage's free space, logging
     * when it is short.
     * <p>Claims are released whatever the space left, as delivering their items frees it.
     */
    static void releaseExpiredClaims(PersistentQueue<RelaySession> relayQueue, long now) {
        try {
            int released = relayQueue.releaseExpiredClaims(now);
            if (released > 0) {
                log.info("Released {} expired queue claims", released);
                QueueMetrics.incrementReleasedClaims(released);
            }
            QueueDiskSpaceGuard.requireWritableStorageAndQueueSpace();
        } catch (Exception e) {
            log.error("RelayQueueService housekeeping error: {}", e.getMessage(), e);
        }
    }

    /**
     * Whether housekeeping reports the queue, as it does once every {@link #QUEUE_REPORT_INTERVAL_SECONDS}.
     */
    static boolean queueReportDue(long now) {
        if (now < nextQueueReportEpochSeconds) {
            return false;
        }
        nextQueueReportEpochSeconds = now + QUEUE_REPORT_INTERVAL_SECONDS;
        return true;
    }

    /**
     * Gauges the queue's rows by owner and its ID, and checks this node's node ID, every
     * {@link #QUEUE_REPORT_INTERVAL_SECONDS} during housekeeping.
     * <p>None of them stops housekeeping when the queue does not answer.
     */
    static void reportQueue(PersistentQueue<RelaySession> relayQueue) {
        try {
            QueueMetrics.recordRows(relayQueue.countByOwner());
        } catch (Exception e) {
            log.error("Queue rows not counted: {}", e.getMessage());
        }
        try {
            QueueMetrics.recordQueueId(relayQueue.getQueueId());
        } catch (Exception e) {
            log.error("Queue ID not recorded: {}", e.getMessage());
        }
        checkNodeId(relayQueue);
    }

    /**
     * Warns when this node has no node ID while other nodes own rows of its MariaDB or PostgreSQL
     * queue, as they may then claim the rows it queues though their message files are only here.
     * <p>Checked at start and again during housekeeping, as nodes starting together on a new table
     * own no rows yet. Each warning is logged once; a queue that does not answer keeps the last.
     * <p>Also warns of other nodes' rows that no node claims, as {@link #checkIdleOwners} does.
     */
    static void checkNodeId(PersistentQueue<RelaySession> relayQueue) {
        String warning;
        try {
            warning = relayQueue.missingNodeId();
        } catch (Exception e) {
            log.debug("Queue row owners not checked: {}", e.getMessage());
            return;
        }
        if (warning != null && !warning.equals(missingNodeIdWarning)) {
            log.warn(warning);
        }
        missingNodeIdWarning = warning;
        checkIdleOwners(relayQueue, Instant.now().getEpochSecond());
    }

    /**
     * Warns when other nodes' rows have waited over {@link #IDLE_OWNER_SECONDS} past their due
     * time, or their expired claim, while those nodes hold no live claim, naming the nodes: a node
     * whose node ID changed, or that was retired without handing its rows over, leaves them to a
     * node ID nothing claims for until another node adopts them. They are not adopted here, as
     * only the node holding their message files can take them.
     * <p>Each set of nodes is warned of once; a queue that does not answer keeps the last.
     */
    static void checkIdleOwners(PersistentQueue<RelaySession> relayQueue, long now) {
        Map<String, Long> waiting;
        try {
            waiting = relayQueue.waitingRowsOfIdleOwners(now, now - IDLE_OWNER_SECONDS);
        } catch (Exception e) {
            log.debug("Queue rows waiting for idle nodes not checked: {}", e.getMessage());
            return;
        }
        if (!waiting.isEmpty() && !waiting.keySet().equals(idleOwnersWarned)) {
            List<String> owners = new ArrayList<>();
            waiting.forEach((owner, rows) -> owners.add(owner + " (" + rows + (rows == 1 ? " row)" : " rows)")));
            log.warn("Queue rows of nodes {} have waited over {} minutes with no live claim by their node. If a node's"
                            + " ID changed or it was retired, its rows wait for that ID: hand them to the node holding"
                            + " their message files with POST /client/queue/adopt and \"fromNode\"",
                    String.join(", ", owners), IDLE_OWNER_SECONDS / 60);
        }
        idleOwnersWarned = Set.copyOf(waiting.keySet());
    }

    /**
     * Extends the claims of items still being delivered, and of outcomes not yet committed, once
     * less than half the claim timeout is left, so a long delivery or a delayed commit does not let
     * the item be claimed and delivered again by another worker.
     *
     * <p>A delivery still running {@code queue.maxDeliverySeconds} after it began is no longer
     * extended, so a hung worker does not hold its item forever; once its claim expires the item can
     * be claimed again. A delivery still waiting that long for a free worker, as when the workers
     * hang, is not started at all and its claim is left to expire the same way. Nor is an outcome
     * still waiting to be committed that long after its delivery began, so commits that keep failing
     * do not hold the item forever either.
     *
     * <p>Runs on the dispatcher thread, which also commits outcomes, so an outcome is always
     * checked against the claim as last extended. The worker is still changing the item's session,
     * so only its UID and held claim are read here.
     *
     * <p>A delivery whose claim was lost before it began, as when the dispatcher stalled, is not
     * started either: the item may already be claimed again, here or on another node.
     *
     * <p>Once the queue does not answer an extension, the others wait for the next round, so a
     * database that is down holds the dispatcher for one timeout, not one for each delivery.
     */
    static void renewClaims(PersistentQueue<RelaySession> relayQueue,
                            List<QueueMutation<RelaySession>> pendingOutcomes, long now) {
        boolean unreachable = false;
        for (Delivery delivery : DELIVERING.values()) {
            QueueItem<RelaySession> item = delivery.item();
            Overdue overdue = delivery.overdue(now, MAX_DELIVERY_SECONDS);
            if (overdue == Overdue.WAITING) {
                DELIVERING.remove(item.getUid(), delivery);
                log.warn("Queue delivery waited past maxDeliverySeconds={} for a free worker, it is not started and its claim is left to expire: item={}",
                        MAX_DELIVERY_SECONDS, item.getUid());
                continue;
            }
            if (overdue == Overdue.RUNNING) {
                DELIVERING.remove(item.getUid(), delivery);
                log.warn("Queue delivery ran past maxDeliverySeconds={}, its claim is no longer extended and the item may be delivered again: item={}",
                        MAX_DELIVERY_SECONDS, item.getUid());
                QueueMetrics.incrementOverdueDelivery();
                continue;
            }
            if (unreachable) {
                continue;
            }
            Renewal renewal = renewClaim(relayQueue, item, now);
            if (renewal == Renewal.LOST) {
                DELIVERING.remove(item.getUid(), delivery);
                if (delivery.cancel()) {
                    log.warn("Queue claim expired while its delivery waited for a free worker, it is not started: item={}",
                            item.getUid());
                } else {
                    log.warn("Queue claim expired during delivery, the item may be delivered again: item={}",
                            item.getUid());
                }
                QueueMetrics.incrementLostClaim();
            }
            unreachable = renewal == Renewal.UNREACHABLE;
        }
        for (QueueMutation<RelaySession> outcome : pendingOutcomes) {
            QueueItem<RelaySession> item = outcome.item();
            if (!unreachable && item.hasHeldClaim()
                    && now - item.getHeldClaimSinceEpochSeconds() < MAX_DELIVERY_SECONDS) {
                unreachable = renewClaim(relayQueue, item, now) == Renewal.UNREACHABLE;
            }
        }
    }

    /**
     * Keeps the deliveries of a stopping node that wait for a free worker from starting, and hands
     * back their claims, so shutdown does not cut off a delivery it has just started.
     *
     * <p>Their tasks are taken off the workers' queue and run here, where each returns at once
     * without a result, so the dispatcher no longer waits for them. One a worker took meanwhile
     * returns the same way.
     */
    static void stopUnstarted(PersistentQueue<RelaySession> relayQueue, ThreadPoolExecutor workers, long now) {
        List<QueueItem<RelaySession>> unstarted = new ArrayList<>();
        for (Delivery delivery : List.copyOf(DELIVERING.values())) {
            if (delivery.cancel()) {
                DELIVERING.remove(delivery.item().getUid(), delivery);
                unstarted.add(delivery.item());
            }
        }
        if (workers != null) {
            List<Runnable> waiting = new ArrayList<>();
            workers.getQueue().drainTo(waiting);
            waiting.forEach(Runnable::run);
        }
        releaseClaims(relayQueue, unstarted, now);
    }

    /**
     * Hands back the claims of deliveries still running when the dispatcher stops, so their items
     * can be claimed again at once rather than once their claims expire.
     *
     * <p>Each claim is cut short to now, only while the item is still claimed under the claim its
     * delivery holds, and expired claims are then released. A claim not released here still expires
     * now, and housekeeping releases it. A delivery that goes on after this can still complete, so
     * its item may be delivered twice. Once a claim cannot be released, as while the database is
     * down, the rest are left to expire too, so shutdown does not wait on each in turn.
     */
    static void releaseClaims(PersistentQueue<RelaySession> relayQueue, long now) {
        releaseClaims(relayQueue, DELIVERING.values().stream().map(Delivery::item).toList(), now);
    }

    private static void releaseClaims(PersistentQueue<RelaySession> relayQueue, List<QueueItem<RelaySession>> items,
                                      long now) {
        if (items.isEmpty()) {
            return;
        }
        int ended = 0;
        for (QueueItem<RelaySession> item : items) {
            try {
                if (relayQueue.extendClaim(item, now)) {
                    ended++;
                }
            } catch (RuntimeException e) {
                log.error("Queue claims not released, they expire as they are: item={}, error={}",
                        item.getUid(), e.getMessage());
                break;
            }
        }
        if (ended == 0) {
            return;
        }
        try {
            // Also releases any other claim of this node that has expired, as housekeeping would.
            int released = relayQueue.releaseExpiredClaims(now);
            log.info("Released the queue claims of {} deliveries not finished at shutdown", ended);
            QueueMetrics.incrementReleasedClaims(released);
        } catch (RuntimeException e) {
            log.error("Queue claims not released at shutdown: {}", e.getMessage());
        }
    }

    /**
     * What became of a claim due for renewal.
     */
    private enum Renewal {
        /** Still held, extended or not yet due. */
        HELD,
        /** No longer claimed under the claim the item holds. */
        LOST,
        /** Not known: the queue did not answer. The claim is still held, as it may have been extended. */
        UNREACHABLE
    }

    private static Renewal renewClaim(PersistentQueue<RelaySession> relayQueue, QueueItem<RelaySession> item,
                                      long now) {
        if (item.getHeldClaimUntilEpochSeconds() - now > CLAIM_TIMEOUT_SECONDS / 2) {
            return Renewal.HELD;
        }
        // An extension the queue did not answer is asked for again as it was: if it was applied, the
        // queue refuses this one, and the claim is held under the expiry it has there.
        long unanswered = item.getUnansweredClaimUntilEpochSeconds();
        long claimUntil = unanswered > 0 ? unanswered : now + CLAIM_TIMEOUT_SECONDS;
        boolean refused = false;
        try {
            if (relayQueue.extendClaim(item, claimUntil)) {
                return Renewal.HELD;
            }
            if (unanswered == 0) {
                return Renewal.LOST;
            }
            refused = true;
        } catch (RuntimeException e) {
            log.error("Queue claim not extended: item={}, error={}", item.getUid(), e.getMessage());
            QueueMetrics.incrementClaimRenewalError();
        }
        if (!holdIfExtended(relayQueue, item, claimUntil)) {
            item.awaitClaimExtension(claimUntil);
            return Renewal.UNREACHABLE;
        }
        return refused && item.getHeldClaimUntilEpochSeconds() != claimUntil ? Renewal.LOST : Renewal.HELD;
    }

    /**
     * Holds the claim as extended when an extension that failed, or one the queue did not answer
     * in an earlier round, was applied all the same, such as when the database's reply was lost,
     * so the delivery's outcome is still committed under it.
     *
     * @return False when the queue could not be read either, so it is not answering.
     */
    private static boolean holdIfExtended(PersistentQueue<RelaySession> relayQueue, QueueItem<RelaySession> item,
                                          long claimUntil) {
        try {
            QueueItem<RelaySession> stored = relayQueue.getByUID(item.getUid());
            if (stored != null && stored.getState() == QueueItemState.CLAIMED
                    && item.getHeldClaimOwner().equals(stored.getClaimOwner())
                    && stored.getClaimedUntilEpochSeconds() == claimUntil) {
                item.renewHeldClaim(claimUntil);
                log.info("Queue claim extended although its extension failed: item={}", item.getUid());
            }
            return true;
        } catch (RuntimeException e) {
            log.warn("Queue claim not checked after its extension failed: item={}, error={}", item.getUid(),
                    e.getMessage());
            return false;
        }
    }

    static boolean collectResult(QueueMutationBatch.Builder<RelaySession> mutationBuilder,
                                 List<PendingCleanup> pendingCleanupPaths,
                                 RelayQueueWorkResult result,
                                 long nowMillis) {
        if (result == null) {
            return false;
        }
        boolean changed = false;
        QueueMutation<RelaySession> outcome = null;
        if (result.mutation() != null) {
            // Notifications go with their outcome, so a stale outcome does not enqueue them.
            outcome = result.mutation().withDerivedItems(result.newItems());
            mutationBuilder.addMutation(outcome);
            changed = true;
        } else if (!result.newItems().isEmpty()) {
            mutationBuilder.addNewItems(result.newItems());
            changed = true;
        }
        List<Path> notificationPaths = outcome != null ? RelayDequeue.notificationFiles(result.newItems()) : List.of();
        if (!result.cleanupPaths().isEmpty() || !notificationPaths.isEmpty()) {
            pendingCleanupPaths.add(new PendingCleanup(outcome, result.cleanupPaths(), notificationPaths));
            changed = true;
        }
        if (changed && mutationBuilder.size() == 1) {
            currentOutcomeQueueDepth = 1;
        }
        return changed;
    }

    private static boolean shouldFlush(QueueMutationBatch.Builder<RelaySession> mutationBuilder,
                                       long oldestPendingOutcomeMillis,
                                       int runningTasks,
                                       long nowMillis) {
        if (mutationBuilder.isEmpty()) {
            return false;
        }
        if (mutationBuilder.size() >= OUTCOME_BATCH_SIZE) {
            return true;
        }
        if (runningTasks == 0) {
            return true;
        }
        return oldestPendingOutcomeMillis > 0L && nowMillis - oldestPendingOutcomeMillis >= OUTCOME_FLUSH_MILLIS;
    }

    /**
     * Commits pending outcomes and new items, then removes the files their cleanups name.
     * <p>A batch holds at most one outcome per item, so outcomes of one item from two claims, the
     * first discarded and the second applied, are committed in turn and each keeps its own
     * notifications and files.
     * <p>A commit that fails may still have been applied, such as when the database's reply is
     * lost, so its outcomes are then found stale when it is tried again. Such an outcome counts as
     * applied when its notifications are queued, or, for a delivered item, when its row is gone.
     * <p>After {@value #OUTCOME_COMMIT_ATTEMPTS} failed flushes in a row, outcomes are committed one
     * at a time, so one the database refuses does not hold back the others, nor, once set aside,
     * later outcomes of its item.
     *
     * @return True when anything was committed or cleaned up.
     */
    static boolean flushMutations(PersistentQueue<RelaySession> relayQueue,
                                  QueueMutationBatch.Builder<RelaySession> mutationBuilder,
                                  List<PendingCleanup> pendingCleanupPaths, CommitFailures failures) {
        if (mutationBuilder.isEmpty() && pendingCleanupPaths.isEmpty()) {
            return false;
        }
        if (relayQueue == null) {
            log.warn("RelayQueueService mutation flush skipped because queue is closed");
            return false;
        }

        long startedAt = System.nanoTime();
        int committed = 0;
        boolean flushed = false;
        QueueMutationBatch<RelaySession> batch = null;
        try {
            while (!mutationBuilder.isEmpty() || !pendingCleanupPaths.isEmpty()) {
                batch = mutationBuilder.build();
                if (failures.failedFlushes >= OUTCOME_COMMIT_ATTEMPTS && !batch.mutations().isEmpty()) {
                    QueueMutationBatch<RelaySession> failing = batch;
                    batch = null; // Each part marks its own cleanups when it fails.
                    int committedAlone = commitAlone(relayQueue, mutationBuilder, pendingCleanupPaths, failing, failures);
                    committed += committedAlone;
                    flushed |= committedAlone > 0 || !failing.newItems().isEmpty();
                    if (failing.mutations().stream().anyMatch(failures.failedAlone::containsKey)) {
                        return flushed; // Tried alone again at the next flush.
                    }
                    continue;
                }
                committed += commit(relayQueue, mutationBuilder, pendingCleanupPaths, batch, failures);
                batch = null;
                flushed = true;
            }
            failures.failedFlushes = 0;
            return flushed;
        } catch (Exception e) {
            failures.failedFlushes++;
            failures.failed = true;
            if (failures.failedFlushes == 1) {
                log.error("RelayQueueService commit error: {}", e.getMessage(), e);
            } else {
                // The stack trace was logged with the first of the failures in a row.
                log.error("RelayQueueService commit error: {}", e.getMessage());
            }
            if (batch != null) {
                markUncertain(batch, pendingCleanupPaths);
            }
            return flushed;
        } finally {
            currentOutcomeQueueDepth = mutationBuilder.size();
            lastMutationBatchSize = committed;
            lastMutationCommitDurationMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
        }
    }

    /**
     * Commits one batch, then removes the files of its committed outcomes, and of its discarded
     * ones those the item no longer needs.
     *
     * @return Outcomes committed.
     */
    private static int commit(PersistentQueue<RelaySession> relayQueue,
                              QueueMutationBatch.Builder<RelaySession> mutationBuilder,
                              List<PendingCleanup> pendingCleanupPaths, QueueMutationBatch<RelaySession> batch,
                              CommitFailures failures) {
        Set<String> stale = batch.isEmpty() ? Set.of() : relayQueue.applyMutations(batch);
        // Those found stale because an earlier commit of theirs, which failed, had applied them.
        Set<String> applied = new HashSet<>();
        Set<QueueMutation<RelaySession>> outcomes = Collections.newSetFromMap(new IdentityHashMap<>());
        outcomes.addAll(batch.mutations());
        for (var iterator = pendingCleanupPaths.iterator(); iterator.hasNext(); ) {
            PendingCleanup cleanup = iterator.next();
            if (cleanup.outcome() != null && !outcomes.contains(cleanup.outcome()) && !batch.isEmpty()) {
                continue; // Its outcome waits for a following batch.
            }
            if (cleanup.outcome() != null && (batch.isEmpty() || stale.contains(cleanup.outcome().item().getUid()))) {
                // The item may be claimed again, or was set aside, and still needs its files.
                // The discarded outcome's notifications were not queued.
                deletePaths(cleanup.uncertain() ? uncertainCleanupPaths(relayQueue, cleanup, applied)
                        : cleanup.notificationPaths());
            } else {
                deletePaths(cleanup.paths());
            }
            iterator.remove();
        }
        Set<String> discarded = new HashSet<>(stale);
        discarded.removeAll(applied);
        if (!discarded.isEmpty()) {
            log.warn("Discarded queue outcomes the queue did not apply, their claim expired or the item was set aside: uids={}", discarded);
            QueueMetrics.incrementDiscardedOutcomes(discarded.size());
        }
        mutationBuilder.remove(batch);
        batch.mutations().forEach(failures.failedAlone::remove);
        return batch.mutations().size();
    }

    /**
     * Commits a batch that keeps failing one part at a time, its new items first, so an outcome
     * the database refuses does not hold back the others. An outcome that fails alone while the
     * database takes other writes, {@value #OUTCOME_COMMIT_ATTEMPTS} times or more over as many
     * flushes and {@value #OUTCOME_SET_ASIDE_MILLIS} ms, is set aside. Those writes are the other
     * parts or, when none commits, as for an outcome alone in its batch, an extension of a failed
     * outcome's claim to when it already ends.
     *
     * @return Outcomes committed.
     * @throws RuntimeException When the database takes no write, as when it is down or read-only,
     *                          so no outcome is blamed.
     */
    private static int commitAlone(PersistentQueue<RelaySession> relayQueue,
                                   QueueMutationBatch.Builder<RelaySession> mutationBuilder,
                                   List<PendingCleanup> pendingCleanupPaths, QueueMutationBatch<RelaySession> batch,
                                   CommitFailures failures) {
        boolean anyCommitted = false;
        if (!batch.newItems().isEmpty()) {
            // New items failing alone are no outcome's fault, so this flush fails.
            commit(relayQueue, mutationBuilder, pendingCleanupPaths,
                    new QueueMutationBatch<>(List.of(), batch.newItems()), failures);
            anyCommitted = true;
        }
        int committed = 0;
        List<QueueMutation<RelaySession>> failed = new ArrayList<>();
        RuntimeException failure = null;
        for (QueueMutation<RelaySession> outcome : batch.mutations()) {
            QueueMutationBatch<RelaySession> part = new QueueMutationBatch<>(List.of(outcome), List.of());
            try {
                committed += commit(relayQueue, mutationBuilder, pendingCleanupPaths, part, failures);
                anyCommitted = true;
            } catch (RuntimeException e) {
                markUncertain(part, pendingCleanupPaths);
                failed.add(outcome);
                failure = e;
                if (!anyCommitted) {
                    // Reading the item tells a database that is down, which fails this flush, from one
                    // that refuses this outcome.
                    relayQueue.getByUID(outcome.item().getUid());
                }
            }
        }
        if (!anyCommitted && !takesWrites(relayQueue, failed)) {
            throw failure;
        }
        for (QueueMutation<RelaySession> outcome : failed) {
            if (failures.keepsFailingAlone(outcome)) {
                setAside(relayQueue, mutationBuilder, pendingCleanupPaths, outcome, failures);
            }
        }
        return committed;
    }

    /**
     * Checks whether the queue takes a write while it refuses these outcomes, by extending the
     * claim of the first that holds one to when it already ends.
     */
    private static boolean takesWrites(PersistentQueue<RelaySession> relayQueue,
                                       List<QueueMutation<RelaySession>> outcomes) {
        for (QueueMutation<RelaySession> outcome : outcomes) {
            QueueItem<RelaySession> item = outcome.item();
            if (item.hasHeldClaim()) {
                try {
                    // Answered either way, even when the claim is no longer held.
                    relayQueue.extendClaim(item, item.getHeldClaimUntilEpochSeconds());
                    return true;
                } catch (RuntimeException e) {
                    return false;
                }
            }
        }
        return false;
    }

    /**
     * Discards an outcome the database keeps refusing while it takes other writes. Its claim is no
     * longer extended, so once it expires the item is delivered again; the notifications that went
     * with the outcome are not queued.
     */
    private static void setAside(PersistentQueue<RelaySession> relayQueue,
                                 QueueMutationBatch.Builder<RelaySession> mutationBuilder,
                                 List<PendingCleanup> pendingCleanupPaths, QueueMutation<RelaySession> outcome,
                                 CommitFailures failures) {
        mutationBuilder.remove(new QueueMutationBatch<>(List.of(outcome), List.of()));
        failures.failedAlone.remove(outcome);
        log.error("Queue outcome set aside after its commit kept failing for {} s while the queue took other writes, the item is delivered again once its claim expires: uid={}",
                TimeUnit.MILLISECONDS.toSeconds(OUTCOME_SET_ASIDE_MILLIS), outcome.item().getUid());
        QueueMetrics.incrementDiscardedOutcomes(1);
        for (var iterator = pendingCleanupPaths.iterator(); iterator.hasNext(); ) {
            PendingCleanup cleanup = iterator.next();
            if (cleanup.outcome() == outcome) {
                // A failed commit may still have been applied.
                deletePaths(cleanup.uncertain() ? uncertainCleanupPaths(relayQueue, cleanup, new HashSet<>())
                        : cleanup.notificationPaths());
                iterator.remove();
            }
        }
    }

    /**
     * Marks the cleanups of a batch whose commit failed, which may have been applied all the same.
     */
    private static void markUncertain(QueueMutationBatch<RelaySession> batch, List<PendingCleanup> pendingCleanupPaths) {
        Set<QueueMutation<RelaySession>> outcomes = Collections.newSetFromMap(new IdentityHashMap<>());
        outcomes.addAll(batch.mutations());
        pendingCleanupPaths.replaceAll(cleanup -> cleanup.outcome() != null && outcomes.contains(cleanup.outcome())
                ? new PendingCleanup(cleanup.outcome(), cleanup.paths(), cleanup.notificationPaths(), true)
                : cleanup);
    }

    /**
     * Gets the files to delete for an outcome found stale after an earlier commit of it failed:
     * those of an applied outcome when that commit was applied, else those of a discarded one.
     *
     * @param applied Gets the item's UID when that commit was applied, so the outcome is not reported discarded.
     * @return No files when the queue cannot tell, so neither the item nor its notifications lose theirs.
     */
    private static List<Path> uncertainCleanupPaths(PersistentQueue<RelaySession> relayQueue, PendingCleanup cleanup,
                                                    Set<String> applied) {
        QueueMutation<RelaySession> outcome = cleanup.outcome();
        try {
            boolean stored = outcome.derivedItems().isEmpty()
                    ? isStoredAsLeftBy(outcome, relayQueue.getByUID(outcome.item().getUid()))
                    : outcome.derivedItems().stream().anyMatch(item -> relayQueue.getByUID(item.getUID()) != null);
            if (stored) {
                applied.add(outcome.item().getUid());
                log.info("Queue outcome was applied by the commit that failed: uid={}", outcome.item().getUid());
            }
            return stored ? cleanup.paths() : cleanup.notificationPaths();
        } catch (RuntimeException e) {
            log.warn("Kept the files of queue item {}, not knowing whether its outcome was applied: {}",
                    outcome.item().getUid(), e.getMessage());
            return List.of();
        }
    }

    /**
     * Checks whether an item is stored as an outcome leaves it: removed, dead with the outcome's
     * error, or ready at the time the outcome tries it again.
     *
     * @param stored The item as stored, or null when it is not.
     */
    private static boolean isStoredAsLeftBy(QueueMutation<RelaySession> outcome, QueueItem<RelaySession> stored) {
        return switch (outcome.type()) {
            case ACK -> stored == null;
            case DEAD -> stored != null && stored.getState() == QueueItemState.DEAD
                    && Objects.equals(stored.getLastError(), outcome.lastError());
            case RESCHEDULE, POSTPONE -> stored != null && stored.getState() == QueueItemState.READY
                    && stored.getNextAttemptAtEpochSeconds() == outcome.nextAttemptAtEpochSeconds();
        };
    }

    /**
     * Failed commits of pending outcomes, kept by the dispatcher between flushes.
     */
    static final class CommitFailures {
        private final LongSupplier clock;
        private int failedFlushes;
        // Whether a commit failed since the dispatcher last asked.
        private boolean failed;
        // Outcomes that failed alone while others committed: how often, and since when.
        private final Map<QueueMutation<RelaySession>, AloneFailures> failedAlone = new IdentityHashMap<>();

        CommitFailures() {
            this(System::currentTimeMillis);
        }

        CommitFailures(LongSupplier clock) {
            this.clock = clock;
        }

        /**
         * @return True when a commit failed since this was last asked, so the dispatcher waits before the next.
         */
        boolean takeFailed() {
            boolean result = failed;
            failed = false;
            return result;
        }

        /**
         * Counts a commit of an outcome that failed alone.
         *
         * @return True once it failed {@value #OUTCOME_COMMIT_ATTEMPTS} times or more, the first
         * {@value #OUTCOME_SET_ASIDE_MILLIS} ms ago or longer.
         */
        boolean keepsFailingAlone(QueueMutation<RelaySession> outcome) {
            long now = clock.getAsLong();
            AloneFailures failed = failedAlone.merge(outcome, new AloneFailures(1, now),
                    (known, first) -> new AloneFailures(known.count() + 1, known.sinceMillis()));
            return failed.count() >= OUTCOME_COMMIT_ATTEMPTS && now - failed.sinceMillis() >= OUTCOME_SET_ASIDE_MILLIS;
        }

        private record AloneFailures(int count, long sinceMillis) {
        }
    }

    /**
     * Dispatcher errors in a row, after each of which the dispatcher waits twice as long as after the
     * last, up to {@value #DISPATCH_ERROR_MAX_MILLIS} ms: a queue that fails at once, as one that is
     * down or read-only, is otherwise tried, and its failure logged, hundreds of times a second. The
     * first error in a row is logged with its stack trace, the others without.
     */
    static final class DispatchErrors {
        // Wait after the last error, 0 once the dispatcher works.
        private long backoffMillis;

        /**
         * Logs an error.
         *
         * @return How long to wait before dispatching again.
         */
        long failed(Exception e) {
            boolean first = backoffMillis == 0L;
            backoff();
            if (first) {
                log.error("RelayQueueService dispatcher error, dispatching again in {} ms: {}", backoffMillis,
                        e.getMessage(), e);
            } else {
                log.error("RelayQueueService dispatcher error, dispatching again in {} ms: {}", backoffMillis,
                        e.getMessage());
            }
            return backoffMillis;
        }

        /**
         * Lengthens the wait after an error logged elsewhere.
         *
         * @return How long to wait before dispatching again.
         */
        long backoff() {
            backoffMillis = Math.min(DISPATCH_ERROR_MAX_MILLIS, Math.max(DISPATCH_IDLE_MAX_MILLIS, backoffMillis * 2));
            return backoffMillis;
        }

        /**
         * Notes a dispatch without error, which ends the errors in a row.
         */
        void succeeded() {
            if (backoffMillis > 0L) {
                backoffMillis = 0L;
                log.info("RelayQueueService dispatcher works again");
            }
        }
    }

    /**
     * How far a delivery is past {@code queue.maxDeliverySeconds}.
     */
    enum Overdue {
        /** Within it. */
        NO,
        /** Waited that long for a free worker, so it is stopped and never begins. */
        WAITING,
        /** Began that long ago. */
        RUNNING
    }

    /**
     * An item a worker is delivering, and when the delivery began.
     * <p>Handed to the workers, it may wait for a free one: a worker begins its delivery unless
     * the node stopped it first, and once begun it is no longer stopped.
     */
    static final class Delivery {
        private final QueueItem<RelaySession> item;
        private final long handedOverAtEpochSeconds;
        private long begunAtEpochSeconds;
        private boolean begun;
        private boolean cancelled;

        Delivery(QueueItem<RelaySession> item, long handedOverAtEpochSeconds) {
            this.item = item;
            this.handedOverAtEpochSeconds = handedOverAtEpochSeconds;
        }

        QueueItem<RelaySession> item() {
            return item;
        }

        /**
         * Begins the delivery, from when {@code queue.maxDeliverySeconds} counts, for the outcome
         * it makes too.
         *
         * @return False when the node stopped it first, or its claim ended while it waited, as when
         * the queue could not be reached to extend it, so it must not be delivered.
         */
        synchronized boolean begin(long nowEpochSeconds) {
            begun = !cancelled && !(item.hasHeldClaim() && item.getHeldClaimUntilEpochSeconds() <= nowEpochSeconds);
            if (begun) {
                begunAtEpochSeconds = nowEpochSeconds;
                item.beginHeldClaimDelivery(nowEpochSeconds);
            }
            return begun;
        }

        /**
         * Checks the delivery against the longest one allowed; one that waited that long for a free
         * worker is stopped, so it never begins.
         */
        synchronized Overdue overdue(long nowEpochSeconds, long maxSeconds) {
            if (begun) {
                return nowEpochSeconds - begunAtEpochSeconds >= maxSeconds ? Overdue.RUNNING : Overdue.NO;
            }
            if (nowEpochSeconds - handedOverAtEpochSeconds < maxSeconds) {
                return Overdue.NO;
            }
            cancelled = true;
            return Overdue.WAITING;
        }

        /**
         * @return True when it had not begun, so it never will.
         */
        synchronized boolean cancel() {
            cancelled = !begun;
            return cancelled;
        }
    }

    /**
     * Files to delete once an outcome is committed, and the files of the notifications that go with
     * the outcome, deleted instead if the outcome is discarded. Without an outcome, the files are
     * deleted once the new items are committed.
     */
    record PendingCleanup(QueueMutation<RelaySession> outcome, List<Path> paths, List<Path> notificationPaths,
                          boolean uncertain) {
        PendingCleanup(QueueMutation<RelaySession> outcome, List<Path> paths, List<Path> notificationPaths) {
            this(outcome, paths, notificationPaths, false);
        }
    }

    private static void deletePaths(List<Path> paths) {
        for (Path path : paths) {
            if (path == null || !Files.exists(path)) {
                continue;
            }
            try {
                Files.delete(path);
            } catch (Exception e) {
                log.error("Failed to delete queue envelope file {}: {}", path, e.getMessage());
            }
        }
    }

    /**
     * Stops deliveries, then closes the queue.
     *
     * @see #stopDeliveries()
     */
    public static synchronized void shutdown() {
        stopDeliveries();
        if (queue != null) {
            queue.close();
            queue = null;
        }
    }

    /**
     * Stops claiming and starting deliveries, handing back the claims of those not started, waits
     * up to {@code queue.shutdownGraceSeconds} for running deliveries and commits their outcomes,
     * then hands back the claims of those still running.
     * <p>The queue stays open, for mail SMTP sessions still receive.
     */
    public static synchronized void stopDeliveries() {
        if (!running && dispatcherExecutor == null) {
            return;
        }
        drainUntilMillis = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(SHUTDOWN_GRACE_SECONDS);
        running = false;
        if (scheduler != null) {
            scheduler.shutdown();
            scheduler = null;
        }
        if (dispatcherExecutor != null) {
            dispatcherExecutor.shutdown();
            try {
                if (!dispatcherExecutor.awaitTermination(SHUTDOWN_GRACE_SECONDS + DISPATCHER_STOP_SECONDS, TimeUnit.SECONDS)) {
                    log.warn("Queue dispatcher did not stop in time, forcing shutdown");
                    dispatcherExecutor.shutdownNow();
                }
            } catch (InterruptedException e) {
                dispatcherExecutor.shutdownNow();
                Thread.currentThread().interrupt();
            }
            dispatcherExecutor = null;
        }
        if (workerExecutor != null) {
            workerExecutor.shutdownNow();
            workerExecutor = null;
        }
        completionService = null;
    }

    public static int getClaimTimeoutSeconds() {
        return CLAIM_TIMEOUT_SECONDS;
    }

    public static long getMaxDeliverySeconds() {
        return MAX_DELIVERY_SECONDS;
    }

    public static long getQueueSize() {
        PersistentQueue<RelaySession> q = queue != null ? queue : PersistentQueue.getInstance();
        return q.size();
    }

    public static QueueStats getQueueStats() {
        PersistentQueue<RelaySession> q = queue != null ? queue : PersistentQueue.getInstance();
        return q.stats();
    }

    public static long getLastDispatchEpochSeconds() {
        return lastDispatchEpochSeconds;
    }

    public static long getLastHousekeepingEpochSeconds() {
        return lastHousekeepingEpochSeconds;
    }

    public static long getNextHousekeepingEpochSeconds() {
        return nextHousekeepingEpochSeconds;
    }

    public static int getStartDelaySeconds() {
        return START_DELAY_SECONDS;
    }

    public static int getHousekeepingIntervalSeconds() {
        return HOUSEKEEPING_INTERVAL_SECONDS;
    }

    public static int getWorkerThreads() {
        return WORKER_THREADS;
    }

    public static int getMaxInFlight() {
        return MAX_IN_FLIGHT;
    }

    public static long getDispatchIdleMinMillis() {
        return DISPATCH_IDLE_MIN_MILLIS;
    }

    public static long getDispatchIdleMaxMillis() {
        return DISPATCH_IDLE_MAX_MILLIS;
    }

    public static long getCurrentDispatchIdleMillis() {
        return currentDispatchIdleMillis;
    }

    public static int getOutcomeBatchSize() {
        return OUTCOME_BATCH_SIZE;
    }

    public static long getOutcomeFlushMillis() {
        return OUTCOME_FLUSH_MILLIS;
    }

    public static int getCurrentOutcomeQueueDepth() {
        return currentOutcomeQueueDepth;
    }

    public static int getCurrentInFlight() {
        return currentInFlight;
    }

    public static int getLastMutationBatchSize() {
        return lastMutationBatchSize;
    }

    public static long getLastMutationCommitDurationMillis() {
        return lastMutationCommitDurationMillis;
    }

    static int calculateClaimBudget(int maxClaimPerTick, int maxRunnable, int inFlight) {
        return Math.min(maxClaimPerTick, Math.max(0, maxRunnable - inFlight));
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
