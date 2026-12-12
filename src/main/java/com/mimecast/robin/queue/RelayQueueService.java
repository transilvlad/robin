package com.mimecast.robin.queue;

import com.mimecast.robin.main.Config;
import com.mimecast.robin.queue.metrics.QueueMetrics;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
    private static final long DISPATCH_IDLE_MIN_MILLIS = Config.getServer().getQueue().getLongProperty("dispatchIdleMinMillis", 5L);
    private static final long DISPATCH_IDLE_MAX_MILLIS = Config.getServer().getQueue().getLongProperty("dispatchIdleMaxMillis", 250L);
    private static final int OUTCOME_BATCH_SIZE = Math.toIntExact(
            Config.getServer().getQueue().getLongProperty("outcomeBatchSize", (long) Math.max(1, WORKER_THREADS))
    );
    private static final long OUTCOME_FLUSH_MILLIS = Config.getServer().getQueue().getLongProperty("outcomeFlushMillis", 5L);

    private static volatile ScheduledExecutorService scheduler;
    private static volatile ExecutorService dispatcherExecutor;
    private static volatile ThreadPoolExecutor workerExecutor;
    private static volatile ExecutorCompletionService<RelayQueueWorkResult> completionService;
    private static volatile PersistentQueue<RelaySession> queue;
    private static final String CONSUMER_ID = "robin-" + UUID.randomUUID();
    private static final long CLAIM_RENEW_CHECK_MILLIS = 1000L;
    // Items a worker is delivering, by UID; the worker removes its own entry when it returns.
    private static final Map<String, QueueItem<RelaySession>> DELIVERING = new ConcurrentHashMap<>();
    private static volatile boolean running;
    private static DestinationConcurrency destinations;

    private static volatile long lastDispatchEpochSeconds = 0L;
    private static volatile long lastHousekeepingEpochSeconds = 0L;
    private static volatile long nextHousekeepingEpochSeconds = 0L;
    private static volatile long currentDispatchIdleMillis = DISPATCH_IDLE_MIN_MILLIS;
    private static volatile int currentOutcomeQueueDepth = 0;
    private static volatile int currentInFlight = 0;
    private static volatile int lastMutationBatchSize = 0;
    private static volatile long lastMutationCommitDurationMillis = 0L;

    public static synchronized void run() {
        if (scheduler != null) {
            return;
        }

        RetryScheduler.validateConfiguration();
        destinations = DestinationConcurrency.fromConfig();
        queue = PersistentQueue.getInstance();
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
        log.info("Destination concurrency: maxConcurrentPerDestination={}, destinationDeferSeconds={}",
                Config.getServer().getQueue().getLongProperty("maxConcurrentPerDestination", 0L),
                Config.getServer().getQueue().getLongProperty("destinationDeferSeconds", 5L));

        Runnable housekeepingTask = () -> {
            try {
                long now = Instant.now().getEpochSecond();
                lastHousekeepingEpochSeconds = now;
                nextHousekeepingEpochSeconds = now + HOUSEKEEPING_INTERVAL_SECONDS;

                QueueDiskSpaceGuard.requireWritableStorageAndQueueSpace();
                int released = queue.releaseExpiredClaims(now);
                if (released > 0) {
                    log.info("Released {} expired queue claims", released);
                    QueueMetrics.incrementReleasedClaims(released);
                }
            } catch (Exception e) {
                log.error("RelayQueueService housekeeping error: {}", e.getMessage(), e);
            }
            // Recorded even when storage checks fail, when the counts matter most.
            try {
                QueueMetrics.recordRows(queue.countByOwner());
            } catch (Exception e) {
                log.error("Queue rows not counted: {}", e.getMessage());
            }
        };

        nextHousekeepingEpochSeconds = Instant.now().getEpochSecond() + START_DELAY_SECONDS;
        scheduler.scheduleAtFixedRate(housekeepingTask, START_DELAY_SECONDS, HOUSEKEEPING_INTERVAL_SECONDS, TimeUnit.SECONDS);
        dispatcherExecutor.submit(RelayQueueService::runDispatchLoop);

        Runtime.getRuntime().addShutdownHook(new Thread(RelayQueueService::shutdown));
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
        sleepQuietly(TimeUnit.SECONDS.toMillis(START_DELAY_SECONDS));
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
        int runningTasks = 0;
        long oldestPendingOutcomeMillis = 0L;
        long lastClaimRenewMillis = 0L;
        long idleBackoffMillis = DISPATCH_IDLE_MIN_MILLIS;

        while (running && !Thread.currentThread().isInterrupted()) {
            try {
                boolean progress = false;
                long nowMillis = System.currentTimeMillis();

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
                    if (flushMutations(queue, mutationBuilder, pendingCleanupPaths)) {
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
                int claimBudget = calculateClaimBudget(MAX_CLAIM_BATCH, MAX_IN_FLIGHT, inFlight);
                if (claimBudget > 0) {
                    long now = Instant.now().getEpochSecond();
                    long claimUntil = now + CLAIM_TIMEOUT_SECONDS;
                    List<QueueItem<RelaySession>> claimedItems = queue.claimReady(claimBudget, now, CONSUMER_ID, claimUntil);
                    if (!claimedItems.isEmpty()) {
                        lastDispatchEpochSeconds = now;
                        for (QueueItem<RelaySession> item : claimedItems) {
                            var immediate = dispatchClaimedItem(completionService, destinations, dequeue,
                                    item, now, RetryScheduler.getMaxAgeSeconds());
                            if (immediate.isPresent()) {
                                collectResult(mutationBuilder, pendingCleanupPaths, immediate.get(), nowMillis);
                            } else {
                                runningTasks++;
                            }
                        }
                        currentOutcomeQueueDepth = mutationBuilder.size();
                        currentInFlight = runningTasks + mutationBuilder.size();
                        progress = true;
                    }
                }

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
                log.error("RelayQueueService dispatcher error: {}", e.getMessage(), e);
                sleepQuietly(currentDispatchIdleMillis);
            }
        }

        flushMutations(queue, mutationBuilder, pendingCleanupPaths);
    }

    static Optional<RelayQueueWorkResult> dispatchClaimedItem(
            ExecutorCompletionService<RelayQueueWorkResult> completion, DestinationConcurrency limits,
            RelayDequeue dequeue, QueueItem<RelaySession> item, long now, long maximumAge) {
        var lease = limits.tryAcquire(item, now, maximumAge);
        boolean expired = DestinationConcurrency.isExpired(item, now, maximumAge);
        if (lease.isEmpty()) {
            log.debug("Deferring saturated queue destination: uid={}", item.getUid());
            return Optional.of(new RelayQueueWorkResult(limits.defer(item, now, maximumAge,
                    "Destination concurrency limit"), List.of(), List.of()));
        }
        DELIVERING.put(item.getUid(), item);
        try {
            completion.submit(() -> {
                try (var context = QueueLogContext.enter(item); var acquired = lease.orElseThrow()) {
                    return expired ? dequeue.expireClaimedItem(item)
                            : dequeue.processClaimedItem(item, Instant.now().getEpochSecond());
                } finally {
                    DELIVERING.remove(item.getUid(), item);
                }
            });
            return Optional.empty();
        } catch (RejectedExecutionException e) {
            DELIVERING.remove(item.getUid(), item);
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
     * Extends the claims of items still being delivered, and of outcomes not yet committed, once
     * less than half the claim timeout is left, so a long delivery or a delayed commit does not let
     * the item be claimed and delivered again by another worker.
     *
     * <p>Runs on the dispatcher thread, which also commits outcomes, so an outcome is always
     * checked against the claim as last extended. The worker is still changing the item's session,
     * so only its UID and held claim are read here.
     */
    static void renewClaims(PersistentQueue<RelaySession> relayQueue,
                            List<QueueMutation<RelaySession>> pendingOutcomes, long now) {
        for (QueueItem<RelaySession> item : DELIVERING.values()) {
            if (!renewClaim(relayQueue, item, now)) {
                DELIVERING.remove(item.getUid(), item);
                log.warn("Queue claim expired during delivery, the item may be delivered again: item={}",
                        item.getUid());
                QueueMetrics.incrementLostClaim();
            }
        }
        for (QueueMutation<RelaySession> outcome : pendingOutcomes) {
            if (outcome.item().hasHeldClaim()) {
                renewClaim(relayQueue, outcome.item(), now);
            }
        }
    }

    /**
     * @return False when the item is no longer claimed under the claim it holds.
     */
    private static boolean renewClaim(PersistentQueue<RelaySession> relayQueue, QueueItem<RelaySession> item,
                                      long now) {
        if (item.getHeldClaimUntilEpochSeconds() - now > CLAIM_TIMEOUT_SECONDS / 2) {
            return true;
        }
        try {
            return relayQueue.extendClaim(item, now + CLAIM_TIMEOUT_SECONDS);
        } catch (RuntimeException e) {
            log.error("Queue claim not extended: item={}, error={}", item.getUid(), e.getMessage());
            QueueMetrics.incrementClaimRenewalError();
            holdIfExtended(relayQueue, item, now + CLAIM_TIMEOUT_SECONDS);
            return true;
        }
    }

    /**
     * Holds the claim as extended when an extension that failed was applied all the same, such as
     * when the database's reply was lost, so the delivery's outcome is still committed under it.
     */
    private static void holdIfExtended(PersistentQueue<RelaySession> relayQueue, QueueItem<RelaySession> item,
                                       long claimUntil) {
        try {
            QueueItem<RelaySession> stored = relayQueue.getByUID(item.getUid());
            if (stored != null && stored.getState() == QueueItemState.CLAIMED
                    && item.getHeldClaimOwner().equals(stored.getClaimOwner())
                    && stored.getClaimedUntilEpochSeconds() == claimUntil) {
                item.renewHeldClaim(claimUntil);
                log.info("Queue claim extended although its extension failed: item={}", item.getUid());
            }
        } catch (RuntimeException e) {
            log.warn("Queue claim not checked after its extension failed: item={}, error={}", item.getUid(),
                    e.getMessage());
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
        if (result.mutation() != null) {
            // Notifications go with their outcome, so a stale outcome does not enqueue them.
            mutationBuilder.addMutation(result.mutation().withDerivedItems(result.newItems()));
            changed = true;
        } else if (!result.newItems().isEmpty()) {
            mutationBuilder.addNewItems(result.newItems());
            changed = true;
        }
        List<Path> notificationPaths = result.mutation() != null ? RelayDequeue.notificationFiles(result.newItems()) : List.of();
        if (!result.cleanupPaths().isEmpty() || !notificationPaths.isEmpty()) {
            String uid = result.mutation() != null ? result.mutation().item().getUid() : null;
            pendingCleanupPaths.add(new PendingCleanup(uid, result.cleanupPaths(), notificationPaths));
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

    static boolean flushMutations(PersistentQueue<RelaySession> relayQueue,
                                  QueueMutationBatch.Builder<RelaySession> mutationBuilder,
                                  List<PendingCleanup> pendingCleanupPaths) {
        if (mutationBuilder.isEmpty() && pendingCleanupPaths.isEmpty()) {
            return false;
        }

        QueueMutationBatch<RelaySession> batch = mutationBuilder.build();
        int cleanupCount = pendingCleanupPaths.size();
        long startedAt = System.nanoTime();
        try {
            if (relayQueue == null) {
                log.warn("RelayQueueService mutation flush skipped because queue is closed");
                return false;
            }
            Set<String> stale = Set.of();
            if (!batch.isEmpty()) {
                stale = relayQueue.applyMutations(batch);
                lastMutationBatchSize = batch.mutations().size();
            } else {
                lastMutationBatchSize = 0;
            }
            if (!stale.isEmpty()) {
                log.warn("Discarded queue outcomes the queue did not apply, their claim expired or the item was set aside: uids={}", stale);
                QueueMetrics.incrementDiscardedOutcomes(stale.size());
            }
            for (PendingCleanup cleanup : pendingCleanupPaths) {
                if (cleanup.uid() != null && stale.contains(cleanup.uid())) {
                    // The item may be claimed again, or was set aside, and still needs its files.
                    // The discarded outcome's notifications were not queued.
                    deletePaths(cleanup.notificationPaths());
                } else {
                    deletePaths(cleanup.paths());
                }
            }
            mutationBuilder.clear();
            pendingCleanupPaths.clear();
            currentOutcomeQueueDepth = 0;
            lastMutationCommitDurationMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
            return batch.mutations().size() > 0 || !batch.newItems().isEmpty() || cleanupCount > 0;
        } catch (Exception e) {
            lastMutationCommitDurationMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
            log.error("RelayQueueService commit error: {}", e.getMessage(), e);
            return false;
        }
    }

    /**
     * Files to delete once the outcome of the item with this UID is committed, and the files of the
     * notifications that go with the outcome, deleted instead if the outcome is discarded.
     */
    record PendingCleanup(String uid, List<Path> paths, List<Path> notificationPaths) {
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

    public static synchronized void shutdown() {
        running = false;
        if (scheduler != null) {
            scheduler.shutdown();
            scheduler = null;
        }
        if (dispatcherExecutor != null) {
            dispatcherExecutor.shutdownNow();
            dispatcherExecutor = null;
        }
        if (workerExecutor != null) {
            workerExecutor.shutdownNow();
            workerExecutor = null;
        }
        completionService = null;
        if (queue != null) {
            queue.close();
            queue = null;
        }
    }

    public static int getClaimTimeoutSeconds() {
        return CLAIM_TIMEOUT_SECONDS;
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
