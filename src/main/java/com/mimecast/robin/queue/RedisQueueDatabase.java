package com.mimecast.robin.queue;

import com.mimecast.robin.config.BasicConfig;
import com.mimecast.robin.config.server.RedisConfig;
import com.mimecast.robin.db.RedisPools;
import com.mimecast.robin.main.Config;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPoolConfig;
import redis.clients.jedis.Pipeline;
import redis.clients.jedis.PipeliningBase;
import redis.clients.jedis.Response;
import redis.clients.jedis.Transaction;
import redis.clients.jedis.util.Pool;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Redis-backed scheduled work queue.
 *
 * @param <T> payload type
 */
public class RedisQueueDatabase<T extends Serializable> implements QueueDatabase<T> {
    private static final Logger log = LogManager.getLogger(RedisQueueDatabase.class);
    private static final int MAX_MUTATION_ATTEMPTS = 5;
    // Items whose metadata a listing reads in one round trip.
    private static final int LIST_BATCH = 1000;
    // Opens a script that changes an item only while it is under the claim given by ARGV[1] to
    // ARGV[3], see claimFence: KEYS[1] is the item's meta hash.
    private static final String CLAIM_FENCE = """
            local meta = KEYS[1]
            if redis.call('HGET', meta, 'state') ~= ARGV[1]
                or redis.call('HGET', meta, 'claimOwner') ~= ARGV[2]
                or redis.call('HGET', meta, 'claimedUntil') ~= ARGV[3] then
              return 0
            end
            """;

    private Pool<Jedis> jedisPool;
    private final RedisConfig redisConfig;
    private final String queueKey;
    // Set while reading the queue ID fails, so the failure is logged once.
    private final AtomicBoolean queueIdFailing = new AtomicBoolean();

    public RedisQueueDatabase() {
        this(Config.getServer().getQueue().getMapProperty("queueRedis"));
    }

    /**
     * Constructs a Redis queue database from its {@code queueRedis} settings.
     *
     * @param settings Settings: where Redis is, how to connect, and the queue's key.
     */
    RedisQueueDatabase(Map<String, Object> settings) {
        this.redisConfig = new RedisConfig(settings);
        this.queueKey = new BasicConfig(settings).getStringProperty("queueKey", "robin:queue");
    }

    @Override
    public void initialize() {
        try {
            JedisPoolConfig poolConfig = RedisPools.poolConfig(redisConfig);
            poolConfig.setMinIdle(1);
            poolConfig.setTestOnBorrow(true);
            RedisPools.Target target = RedisPools.target("queueRedis", redisConfig, poolConfig);
            this.jedisPool = target.pool().get();
            try (Jedis jedis = jedisPool.getResource()) {
                jedis.ping();
            }
            log.info("Redis queue database {} at {}", queueKey, target.address());
        } catch (Exception e) {
            throw new RuntimeException("Failed to initialize Redis queue database", e);
        }
    }

    @Override
    public QueueItem<T> enqueue(QueueItem<T> item) {
        Jedis jedis;
        try {
            jedis = jedisPool.getResource();
        } catch (Exception e) {
            log.error("Failed to enqueue item, no Redis connection: {}", e.getMessage());
            throw new QueueUnavailableException("Failed to enqueue item", e);
        }
        try (jedis) {
            Pipeline pipeline = jedis.pipelined();
            enqueuePipeline(pipeline, item.readyAt(item.getNextAttemptAtEpochSeconds()).syncFromPayload());
            pipeline.sync();
            return item;
        } catch (Exception e) {
            log.error("Failed to enqueue item: {}", e.getMessage(), e);
            throw new RuntimeException("Failed to enqueue item", e);
        }
    }

    @Override
    public Set<String> applyMutations(QueueMutationBatch<T> batch) {
        if (batch == null || batch.isEmpty()) {
            return Set.of();
        }

        List<QueueMutation<T>> mutations = new ArrayList<>();
        for (QueueMutation<T> mutation : batch.mutations()) {
            if (mutation != null && mutation.item() != null) {
                mutations.add(mutation);
            }
        }
        List<String> watched = new ArrayList<>();
        for (QueueMutation<T> mutation : mutations) {
            if (mutation.type() != QueueMutationType.ACK || mutation.item().hasHeldClaim()) {
                watched.add(metaKey(mutation.item().getUid()));
            }
        }

        Jedis jedis;
        try {
            jedis = jedisPool.getResource();
        } catch (Exception e) {
            log.error("Failed to apply queue mutations, no Redis connection: {}", e.getMessage());
            throw new QueueUnavailableException("Failed to apply queue mutations", e);
        }
        try (jedis) {
            // The batch is written in one transaction, so a failed write leaves nothing applied for
            // a retry to find stale. Watching the items aborts it if any claim changes, or an item
            // is removed, between the check and the write; it is then checked again. An item that
            // is gone is not written again, as a dead one an administrator retries after it was
            // removed with its files, as the other backends do not either.
            for (int attempt = 1; ; attempt++) {
                if (!watched.isEmpty()) {
                    jedis.watch(watched.toArray(new String[0]));
                }
                Set<String> stale = new LinkedHashSet<>();
                for (QueueMutation<T> mutation : mutations) {
                    if (mutation.type() == QueueMutationType.ACK && !mutation.item().hasHeldClaim()) {
                        continue;
                    }
                    QueueItem<T> stored = storedClaim(jedis.hgetAll(metaKey(mutation.item().getUid())));
                    if (mutation.isStale(stored) || stored == null && mutation.type() != QueueMutationType.ACK) {
                        stale.add(mutation.item().getUid());
                    }
                }

                Transaction transaction = jedis.multi();
                for (QueueMutation<T> mutation : mutations) {
                    if (!stale.contains(mutation.item().getUid())) {
                        applyMutation(transaction, mutation);
                    }
                }
                for (T newItem : batch.itemsToEnqueue(stale)) {
                    enqueuePipeline(transaction, QueueItem.ready(newItem));
                }
                if (transaction.exec() != null) {
                    return stale;
                }
                if (attempt >= MAX_MUTATION_ATTEMPTS) {
                    throw new IllegalStateException("Queue items kept changing while outcomes were applied");
                }
            }
        } catch (Exception e) {
            log.error("Failed to apply queue mutations: {}", e.getMessage(), e);
            throw new RuntimeException("Failed to apply queue mutations", e);
        }
    }

    /**
     * Reads the claim recorded in an item's metadata, without its payload.
     *
     * @return Item carrying the stored state and claim, or null when the item is gone.
     */
    QueueItem<T> storedClaim(Map<String, String> meta) {
        return meta == null || meta.isEmpty() ? null : decodeMeta(meta, null);
    }

    private void applyMutation(PipeliningBase commands, QueueMutation<T> mutation) {
        QueueItem<T> item = mutation.item();
        switch (mutation.type()) {
            case ACK -> deletePipeline(commands, item.getUid());
            case RESCHEDULE -> {
                item.readyAt(mutation.nextAttemptAtEpochSeconds())
                        .setLastError(mutation.lastError())
                        .syncFromPayload();
                commands.set(payloadKey(item.getUid()).getBytes(), QueuePayloadCodec.serialize(item.getPayload()));
                commands.hset(metaKey(item.getUid()), encodeMeta(item));
                commands.zrem(claimedKey(), item.getUid());
                commands.zrem(deadKey(), item.getUid());
                commands.zadd(readyKey(), item.getNextAttemptAtEpochSeconds(), item.getUid());
                commands.zadd(createdKey(), item.getCreatedAtEpochSeconds(), item.getUid());
            }
            case POSTPONE -> {
                // The fields as claimed, which the payload left as stored agrees with.
                item.readyAt(mutation.nextAttemptAtEpochSeconds()).setLastError(mutation.lastError());
                commands.hset(metaKey(item.getUid()), encodeMeta(item));
                commands.zrem(claimedKey(), item.getUid());
                commands.zrem(deadKey(), item.getUid());
                commands.zadd(readyKey(), item.getNextAttemptAtEpochSeconds(), item.getUid());
            }
            case DEAD -> {
                item.dead(mutation.lastError()).syncFromPayload();
                commands.set(payloadKey(item.getUid()).getBytes(), QueuePayloadCodec.serialize(item.getPayload()));
                commands.hset(metaKey(item.getUid()), encodeMeta(item));
                commands.zrem(readyKey(), item.getUid());
                commands.zrem(claimedKey(), item.getUid());
                commands.zadd(deadKey(), item.getCreatedAtEpochSeconds(), item.getUid());
                commands.zadd(createdKey(), item.getCreatedAtEpochSeconds(), item.getUid());
            }
        }
    }

    @Override
    public List<QueueItem<T>> claimReady(int limit, long nowEpochSeconds, String consumerId, long claimUntilEpochSeconds) {
        if (limit <= 0) {
            return List.of();
        }

        String script = """
                local ids = redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', ARGV[1], 'LIMIT', 0, ARGV[2])
                for _, id in ipairs(ids) do
                  redis.call('ZREM', KEYS[1], id)
                  redis.call('ZADD', KEYS[2], ARGV[3], id)
                  redis.call('HSET', ARGV[4] .. id .. ':meta',
                    'state', ARGV[5],
                    'claimOwner', ARGV[6],
                    'claimedUntil', ARGV[3],
                    'updatedAt', ARGV[1])
                end
                return ids
                """;

        try (Jedis jedis = jedisPool.getResource()) {
            @SuppressWarnings("unchecked")
            List<String> ids = (List<String>) jedis.eval(script, List.of(readyKey(), claimedKey()),
                    List.of(String.valueOf(nowEpochSeconds), String.valueOf(limit), String.valueOf(claimUntilEpochSeconds),
                            keyPrefix(), QueueItemState.CLAIMED.name(), consumerId));
            if (ids.isEmpty()) {
                return List.of();
            }

            Pipeline pipeline = jedis.pipelined();
            List<Response<Map<String, String>>> metaResponses = new ArrayList<>(ids.size());
            List<Response<byte[]>> payloadResponses = new ArrayList<>(ids.size());
            for (String uid : ids) {
                metaResponses.add(pipeline.hgetAll(metaKey(uid)));
                payloadResponses.add(pipeline.get(payloadKey(uid).getBytes()));
            }
            pipeline.sync();

            List<QueueItem<T>> claimed = new ArrayList<>(ids.size());
            for (int i = 0; i < ids.size(); i++) {
                Map<String, String> meta = metaResponses.get(i).get();
                byte[] payload = payloadResponses.get(i).get();
                if (meta == null || meta.isEmpty()) {
                    continue;
                }
                if (payload == null) {
                    setAsideUnreadable(jedis, ids.get(i), "payload is missing", nowEpochSeconds, consumerId,
                            claimUntilEpochSeconds);
                    continue;
                }
                try {
                    claimed.add(decodeItem(meta, payload).holdClaim());
                } catch (QueuePayloadException e) {
                    setAsideUnreadable(jedis, ids.get(i), e.getMessage(), nowEpochSeconds, consumerId,
                            claimUntilEpochSeconds);
                } catch (IllegalArgumentException e) {
                    // A queue field, such as a count or a time, that does not parse.
                    setAsideUnreadable(jedis, ids.get(i), "its queue fields are invalid: " + e.getMessage(),
                            nowEpochSeconds, consumerId, claimUntilEpochSeconds);
                }
            }
            return claimed;
        } catch (Exception e) {
            log.error("Failed to claim ready items: {}", e.getMessage(), e);
            throw new RuntimeException("Failed to claim ready items", e);
        }
    }

    /**
     * Hands back the claim of an item that cannot be read, as its payload is missing or corrupt or a
     * queue field does not parse, and sets it aside for {@link #UNREADABLE_RETRY_SECONDS}, so it does
     * not fail the claims of the items due with it. Only an item still under this claim changes.
     */
    private void setAsideUnreadable(Jedis jedis, String uid, String reason, long nowEpochSeconds, String consumerId,
                                    long claimUntilEpochSeconds) {
        String script = CLAIM_FENCE + """
                redis.call('ZREM', KEYS[2], ARGV[8])
                redis.call('ZADD', KEYS[3], ARGV[5], ARGV[8])
                redis.call('HSET', meta,
                  'state', ARGV[4],
                  'claimOwner', '',
                  'claimedUntil', '0',
                  'nextAttemptAt', ARGV[5],
                  'updatedAt', ARGV[6],
                  'lastError', ARGV[7])
                return 1
                """;
        long next = nowEpochSeconds + UNREADABLE_RETRY_SECONDS;
        List<String> args = new ArrayList<>(claimFence(consumerId, claimUntilEpochSeconds));
        args.addAll(List.of(QueueItemState.READY.name(), String.valueOf(next), String.valueOf(nowEpochSeconds),
                "Queue item cannot be read: " + reason, uid));
        Object result = jedis.eval(script, List.of(metaKey(uid), claimedKey(), readyKey()), args);
        if (((Number) result).intValue() > 0) {
            log.error("Queue item {} is set aside for {}s, as it cannot be read: {}",
                    uid, UNREADABLE_RETRY_SECONDS, reason);
        }
    }

    /**
     * The arguments {@link #CLAIM_FENCE} checks, for an item under the given claim.
     */
    private static List<String> claimFence(String owner, long claimUntilEpochSeconds) {
        return List.of(QueueItemState.CLAIMED.name(), owner, String.valueOf(claimUntilEpochSeconds));
    }

    @Override
    public QueueItem<T> claimByUID(String uid, String consumerId, long claimUntilEpochSeconds) {
        // Read before it is claimed, so an item that cannot be read fails here and is not left claimed.
        if (getByUID(uid) == null) {
            return null;
        }
        // Membership of the ready set is the READY state; moving it in one script makes the claim atomic.
        String script = """
                if not redis.call('ZSCORE', KEYS[1], ARGV[1]) then
                  return 0
                end
                redis.call('ZREM', KEYS[1], ARGV[1])
                redis.call('ZADD', KEYS[2], ARGV[2], ARGV[1])
                redis.call('HSET', ARGV[3] .. ARGV[1] .. ':meta',
                  'state', ARGV[4],
                  'claimOwner', ARGV[5],
                  'claimedUntil', ARGV[2],
                  'updatedAt', ARGV[6])
                return 1
                """;
        try (Jedis jedis = jedisPool.getResource()) {
            Object claimed = jedis.eval(script, List.of(readyKey(), claimedKey()),
                    List.of(uid, String.valueOf(claimUntilEpochSeconds), keyPrefix(), QueueItemState.CLAIMED.name(),
                            consumerId, String.valueOf(System.currentTimeMillis() / 1000)));
            if (((Number) claimed).intValue() == 0) {
                return null;
            }
        } catch (Exception e) {
            log.error("Failed to claim queue item {}: {}", uid, e.getMessage(), e);
            throw new RuntimeException("Failed to claim queue item", e);
        }
        QueueItem<T> item = getByUID(uid);
        return item == null ? null : item.holdClaim();
    }

    @Override
    public boolean acknowledge(String uid) {
        return deleteByUID(uid);
    }

    @Override
    public boolean reschedule(QueueItem<T> item, long nextAttemptAtEpochSeconds, String lastError) {
        try {
            boolean exists = getByUID(item.getUid()) != null;
            Set<String> stale = applyMutations(new QueueMutationBatch<>(List.of(QueueMutation.reschedule(item, nextAttemptAtEpochSeconds, lastError)), List.of()));
            return exists && stale.isEmpty();
        } catch (Exception e) {
            log.error("Failed to reschedule item {}: {}", item.getUid(), e.getMessage(), e);
            throw new RuntimeException("Failed to reschedule item", e);
        }
    }

    @Override
    public int releaseExpiredClaims(long nowEpochSeconds) {
        String script = """
                local ids = redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', ARGV[1])
                for _, id in ipairs(ids) do
                  redis.call('ZREM', KEYS[1], id)
                  redis.call('ZADD', KEYS[2], ARGV[1], id)
                  redis.call('HSET', ARGV[2] .. id .. ':meta',
                    'state', ARGV[3],
                    'claimOwner', '',
                    'claimedUntil', '0',
                    'nextAttemptAt', ARGV[1],
                    'updatedAt', ARGV[1])
                end
                return #ids
                """;
        try (Jedis jedis = jedisPool.getResource()) {
            Object result = jedis.eval(script, List.of(claimedKey(), readyKey()),
                    List.of(String.valueOf(nowEpochSeconds), keyPrefix(), QueueItemState.READY.name()));
            return ((Number) result).intValue();
        } catch (Exception e) {
            log.error("Failed to release expired claims: {}", e.getMessage(), e);
            throw new RuntimeException("Failed to release expired claims", e);
        }
    }

    @Override
    public boolean extendClaim(QueueItem<T> item, long claimUntilEpochSeconds) {
        if (!item.hasHeldClaim()) {
            return false;
        }
        String script = CLAIM_FENCE + """
                redis.call('HSET', meta, 'claimedUntil', ARGV[4], 'updatedAt', ARGV[5])
                redis.call('ZADD', KEYS[2], ARGV[4], ARGV[6])
                return 1
                """;
        List<String> args = new ArrayList<>(claimFence(item.getHeldClaimOwner(), item.getHeldClaimUntilEpochSeconds()));
        args.addAll(List.of(String.valueOf(claimUntilEpochSeconds), String.valueOf(System.currentTimeMillis() / 1000),
                item.getUid()));
        try (Jedis jedis = jedisPool.getResource()) {
            Object result = jedis.eval(script, List.of(metaKey(item.getUid()), claimedKey()), args);
            if (((Number) result).intValue() == 0) {
                return false;
            }
            item.renewHeldClaim(claimUntilEpochSeconds);
            return true;
        } catch (Exception e) {
            log.error("Failed to extend queue claim: uid={}, error={}", item.getUid(), e.getMessage(), e);
            throw new RuntimeException("Failed to extend queue claim", e);
        }
    }

    @Override
    public boolean markDead(String uid, String lastError) {
        QueueItem<T> item = getByUID(uid);
        if (item == null) {
            return false;
        }
        applyMutations(new QueueMutationBatch<>(List.of(QueueMutation.dead(item, lastError)), List.of()));
        return true;
    }

    @Override
    public long size() {
        try (Jedis jedis = jedisPool.getResource()) {
            return jedis.zcard(readyKey()) + jedis.zcard(claimedKey());
        } catch (Exception e) {
            log.error("Failed to get queue size: {}", e.getMessage(), e);
            throw new RuntimeException("Failed to get queue size", e);
        }
    }

    @Override
    public QueueStats stats() {
        try (Jedis jedis = jedisPool.getResource()) {
            long ready = jedis.zcard(readyKey());
            long claimed = jedis.zcard(claimedKey());
            long dead = jedis.zcard(deadKey());
            long oldestReady = readFirstScore(jedis, readyKey());
            long oldestClaimed = readFirstScore(jedis, claimedKey());
            return new QueueStats(ready, claimed, dead, ready + claimed, oldestReady, oldestClaimed);
        } catch (Exception e) {
            log.error("Failed to get queue stats: {}", e.getMessage(), e);
            throw new RuntimeException("Failed to get queue stats", e);
        }
    }

    /**
     * {@inheritDoc}
     * <p>Items are matched by their metadata, read a batch at a time, and only the page's payloads
     * are read.
     */
    @Override
    public QueuePage<T> list(int offset, int limit, QueueListFilter filter) {
        QueueListFilter effectiveFilter = filter != null ? filter : QueueListFilter.activeOnly();
        int safeOffset = Math.max(0, offset);
        int safeLimit = Math.max(0, limit);
        try (Jedis jedis = jedisPool.getResource()) {
            List<String> ids = jedis.zrange(createdKey(), 0, -1);
            int total = 0;
            Map<String, Map<String, String>> window = new LinkedHashMap<>();
            for (int from = 0; from < ids.size(); from += LIST_BATCH) {
                List<String> batch = ids.subList(from, Math.min(ids.size(), from + LIST_BATCH));
                Pipeline pipeline = jedis.pipelined();
                List<Response<Map<String, String>>> metas = new ArrayList<>(batch.size());
                for (String uid : batch) {
                    metas.add(pipeline.hgetAll(metaKey(uid)));
                }
                pipeline.sync();
                for (int i = 0; i < batch.size(); i++) {
                    Map<String, String> meta = metas.get(i).get();
                    if (meta == null || meta.isEmpty()) {
                        continue;
                    }
                    MetaFields fields = new MetaFields(meta, true);
                    QueueItem<T> listed = applyMeta(QueueItem.unreadable(batch.get(i), fields.number("createdAt")), fields);
                    if (!effectiveFilter.matches(listed)) {
                        continue;
                    }
                    if (total >= safeOffset && window.size() < safeLimit) {
                        window.put(batch.get(i), meta);
                    }
                    total++;
                }
            }

            Pipeline pipeline = jedis.pipelined();
            List<Response<byte[]>> payloads = new ArrayList<>(window.size());
            for (String uid : window.keySet()) {
                payloads.add(pipeline.get(payloadKey(uid).getBytes()));
            }
            pipeline.sync();
            List<QueueItem<T>> page = new ArrayList<>(window.size());
            int i = 0;
            for (Map.Entry<String, Map<String, String>> entry : window.entrySet()) {
                QueueItem<T> item = getListed(entry.getKey(), entry.getValue(), payloads.get(i++).get());
                if (item != null) {
                    page.add(item);
                }
            }
            return new QueuePage<>(total, page);
        } catch (Exception e) {
            log.error("Failed to list queue items: {}", e.getMessage(), e);
            throw new RuntimeException("Failed to list queue items", e);
        }
    }

    @Override
    public QueueItem<T> getByUID(String uid) {
        try (Jedis jedis = jedisPool.getResource()) {
            Map<String, String> meta = jedis.hgetAll(metaKey(uid));
            byte[] payload = jedis.get(payloadKey(uid).getBytes());
            if (meta == null || meta.isEmpty() || payload == null) {
                return null;
            }
            try {
                return decodeItem(meta, payload);
            } catch (IllegalArgumentException e) {
                // A queue field, such as a count or a time, does not parse.
                throw new QueuePayloadException("Queue item " + uid + " cannot be read: " + e.getMessage(), e);
            }
        } catch (QueuePayloadException e) {
            throw e; // Not a queue that does not answer.
        } catch (Exception e) {
            log.error("Failed to get queue item {}: {}", uid, e.getMessage(), e);
            throw new RuntimeException("Failed to get queue item", e);
        }
    }

    /**
     * {@inheritDoc}
     * <p>Checks only that their keys exist, so an item that cannot be read counts too.
     */
    @Override
    public Set<String> existingUIDs(Collection<String> uids) {
        List<String> distinct = new ArrayList<>(new LinkedHashSet<>(uids));
        try (Jedis jedis = jedisPool.getResource()) {
            Pipeline pipeline = jedis.pipelined();
            List<Response<Long>> keys = new ArrayList<>(distinct.size());
            for (String uid : distinct) {
                keys.add(pipeline.exists(metaKey(uid), payloadKey(uid)));
            }
            pipeline.sync();
            Set<String> existing = new HashSet<>();
            for (int i = 0; i < distinct.size(); i++) {
                if (keys.get(i).get() > 0) {
                    existing.add(distinct.get(i));
                }
            }
            return existing;
        } catch (Exception e) {
            log.error("Failed to check queue items: {}", e.getMessage(), e);
            throw new RuntimeException("Failed to check queue items", e);
        }
    }

    /**
     * Gets a listed item, one that cannot be read included, so such an item does not fail every
     * listing it falls in and can be found, and deleted, by its UID. It is listed with the queue
     * fields that can be read; one whose payload is gone is listed the same way, as the listing
     * counts it and a claim sets it aside as one that cannot be read.
     */
    QueueItem<T> getListed(String uid, Map<String, String> meta, byte[] payload) {
        if (meta == null || meta.isEmpty()) {
            return null;
        }
        String reason = "payload is missing";
        if (payload != null) {
            try {
                return decodeItem(meta, payload);
            } catch (QueuePayloadException | IllegalArgumentException e) {
                // Its payload, or a queue field such as a count or a time, does not parse.
                reason = e.getMessage();
            }
        }
        log.warn("Queue item {} listed without its payload, as it cannot be read: {}", uid, reason);
        MetaFields fields = new MetaFields(meta, true);
        return applyMeta(QueueItem.unreadable(uid, fields.number("createdAt")), fields);
    }

    @Override
    public boolean deleteByUID(String uid) {
        if (uid == null || uid.isBlank()) {
            return false;
        }
        try (Jedis jedis = jedisPool.getResource()) {
            boolean exists = jedis.exists(metaKey(uid)) || jedis.exists(payloadKey(uid).getBytes());
            if (!exists) {
                return false;
            }
            Pipeline pipeline = jedis.pipelined();
            deletePipeline(pipeline, uid);
            pipeline.sync();
            return true;
        } catch (Exception e) {
            log.error("Failed to delete queue item {}: {}", uid, e.getMessage(), e);
            throw new RuntimeException("Failed to delete queue item", e);
        }
    }

    @Override
    public boolean deleteUnlessClaimed(String uid, long nowEpochSeconds) {
        if (uid == null || uid.isBlank()) {
            return false;
        }
        String script = """
                local meta = KEYS[1]
                if redis.call('EXISTS', meta, KEYS[2]) == 0 then
                  return 0
                end
                if redis.call('HGET', meta, 'state') == ARGV[1]
                    and tonumber(redis.call('HGET', meta, 'claimedUntil') or '0') > tonumber(ARGV[2]) then
                  return 0
                end
                redis.call('DEL', meta, KEYS[2])
                for i = 3, 6 do
                  redis.call('ZREM', KEYS[i], ARGV[3])
                end
                return 1
                """;
        try (Jedis jedis = jedisPool.getResource()) {
            Object result = jedis.eval(script,
                    List.of(metaKey(uid), payloadKey(uid), createdKey(), readyKey(), claimedKey(), deadKey()),
                    List.of(QueueItemState.CLAIMED.name(), String.valueOf(nowEpochSeconds), uid));
            return ((Number) result).intValue() > 0;
        } catch (Exception e) {
            log.error("Failed to delete queue item {}: {}", uid, e.getMessage(), e);
            throw new RuntimeException("Failed to delete queue item", e);
        }
    }

    @Override
    public List<QueueItem<T>> purgeDead(long deadBeforeEpochSeconds, int limit) {
        // Checked again as it is removed, so an item an administrator retried meanwhile is kept.
        String script = """
                local meta = KEYS[1]
                if redis.call('HGET', meta, 'state') ~= ARGV[1]
                    or tonumber(redis.call('HGET', meta, 'updatedAt') or '0') >= tonumber(ARGV[2]) then
                  return 0
                end
                redis.call('DEL', meta, KEYS[2])
                for i = 3, 6 do
                  redis.call('ZREM', KEYS[i], ARGV[3])
                end
                return 1
                """;
        List<QueueItem<T>> purged = new ArrayList<>();
        try (Jedis jedis = jedisPool.getResource()) {
            int skipped = 0;
            while (purged.size() < limit) {
                // Dead items are scored by when they were created, before they died, so only those
                // created before the time can have died before it.
                List<String> ids = jedis.zrangeByScore(deadKey(), Double.NEGATIVE_INFINITY, deadBeforeEpochSeconds - 1,
                        skipped, Math.min(LIST_BATCH, limit - purged.size()));
                if (ids.isEmpty()) {
                    break;
                }
                Pipeline pipeline = jedis.pipelined();
                List<Response<Map<String, String>>> metas = new ArrayList<>(ids.size());
                List<Response<byte[]>> payloads = new ArrayList<>(ids.size());
                for (String uid : ids) {
                    metas.add(pipeline.hgetAll(metaKey(uid)));
                    payloads.add(pipeline.get(payloadKey(uid).getBytes()));
                }
                pipeline.sync();
                for (int i = 0; i < ids.size(); i++) {
                    String uid = ids.get(i);
                    Object removed = jedis.eval(script,
                            List.of(metaKey(uid), payloadKey(uid), createdKey(), readyKey(), claimedKey(), deadKey()),
                            List.of(QueueItemState.DEAD.name(), String.valueOf(deadBeforeEpochSeconds), uid));
                    if (((Number) removed).intValue() == 0) {
                        skipped++;
                        continue;
                    }
                    QueueItem<T> item = getListed(uid, metas.get(i).get(), payloads.get(i).get());
                    purged.add(item != null ? item : QueueItem.unreadable(uid, 0));
                }
            }
            return purged;
        } catch (Exception e) {
            log.error("Failed to purge dead queue items: {}", e.getMessage(), e);
            if (purged.isEmpty()) {
                throw new RuntimeException("Failed to purge dead queue items", e);
            }
            return purged; // Removed already, and their files are only known from here.
        }
    }

    @Override
    public int deleteByUIDs(List<String> uids) {
        if (uids == null || uids.isEmpty()) {
            return 0;
        }
        int removed = 0;
        for (String uid : new LinkedHashSet<>(uids)) {
            if (deleteByUID(uid)) {
                removed++;
            }
        }
        return removed;
    }

    @Override
    public void clear() {
        try (Jedis jedis = jedisPool.getResource()) {
            List<String> ids = jedis.zrange(createdKey(), 0, -1);
            Pipeline pipeline = jedis.pipelined();
            for (String uid : ids) {
                pipeline.del(payloadKey(uid));
                pipeline.del(metaKey(uid));
            }
            pipeline.del(createdKey(), readyKey(), claimedKey(), deadKey());
            pipeline.sync();
        } catch (Exception e) {
            log.error("Failed to clear queue: {}", e.getMessage(), e);
            throw new RuntimeException("Failed to clear queue", e);
        }
    }

    @Override
    public String getBackendName() {
        return "Redis";
    }

    /**
     * Reads the ID kept under the queue's keys, storing a new one when there is none; nodes
     * starting together store only the first.
     */
    @Override
    public String getQueueId() {
        try (Jedis jedis = jedisPool.getResource()) {
            String id = jedis.get(idKey());
            if (id == null) {
                jedis.setnx(idKey(), UUID.randomUUID().toString());
                id = jedis.get(idKey());
            }
            queueIdFailing.set(false);
            return id;
        } catch (Exception e) {
            if (!queueIdFailing.getAndSet(true)) {
                log.warn("Queue ID not read: {}", e.getMessage());
            }
            return null;
        }
    }

    @Override
    public void close() {
        if (jedisPool != null && !jedisPool.isClosed()) {
            jedisPool.close();
        }
    }

    private void enqueuePipeline(PipeliningBase pipeline, QueueItem<T> item) {
        String uid = item.getUid();
        pipeline.del(payloadKey(uid));
        pipeline.del(metaKey(uid));
        pipeline.set(payloadKey(uid).getBytes(), QueuePayloadCodec.serialize(item.getPayload()));
        pipeline.hset(metaKey(uid), encodeMeta(item));
        pipeline.zadd(createdKey(), item.getCreatedAtEpochSeconds(), uid);
        pipeline.zrem(claimedKey(), uid);
        pipeline.zrem(deadKey(), uid);
        pipeline.zadd(readyKey(), item.getNextAttemptAtEpochSeconds(), uid);
    }

    private void deletePipeline(PipeliningBase pipeline, String uid) {
        pipeline.del(payloadKey(uid));
        pipeline.del(metaKey(uid));
        pipeline.zrem(createdKey(), uid);
        pipeline.zrem(readyKey(), uid);
        pipeline.zrem(claimedKey(), uid);
        pipeline.zrem(deadKey(), uid);
    }

    private Map<String, String> encodeMeta(QueueItem<T> item) {
        Map<String, String> meta = new HashMap<>();
        meta.put("uid", item.getUid());
        meta.put("state", item.getState().name());
        meta.put("createdAt", String.valueOf(item.getCreatedAtEpochSeconds()));
        meta.put("updatedAt", String.valueOf(item.getUpdatedAtEpochSeconds()));
        meta.put("nextAttemptAt", String.valueOf(item.getNextAttemptAtEpochSeconds()));
        meta.put("claimedUntil", String.valueOf(item.getClaimedUntilEpochSeconds()));
        meta.put("claimOwner", item.getClaimOwner() == null ? "" : item.getClaimOwner());
        meta.put("retryCount", String.valueOf(item.getRetryCount()));
        meta.put("protocol", item.getProtocol() == null ? "" : item.getProtocol());
        meta.put("sessionUid", item.getSessionUid() == null ? "" : item.getSessionUid());
        meta.put("lastError", item.getLastError() == null ? "" : item.getLastError());
        return meta;
    }

    private QueueItem<T> decodeItem(Map<String, String> meta, byte[] payloadBytes) {
        QueueItem<T> item = decodeMeta(meta, QueuePayloadCodec.deserialize(payloadBytes));
        item.syncFromPayload();
        return item;
    }

    private QueueItem<T> decodeMeta(Map<String, String> meta, T payload) {
        MetaFields fields = new MetaFields(meta, false);
        return applyMeta(QueueItem.restore(meta.get("uid"), fields.number("createdAt"), payload), fields);
    }

    private QueueItem<T> applyMeta(QueueItem<T> item, MetaFields fields) {
        item.setState(fields.state());
        item.setUpdatedAtEpochSeconds(fields.number("updatedAt"));
        item.setNextAttemptAtEpochSeconds(fields.number("nextAttemptAt"));
        item.setClaimedUntilEpochSeconds(fields.number("claimedUntil"));
        item.setClaimOwner(fields.text("claimOwner"));
        item.setRetryCount((int) fields.number("retryCount"));
        item.setProtocol(fields.text("protocol"));
        item.setSessionUid(fields.text("sessionUid"));
        item.setLastError(fields.text("lastError"));
        return item;
    }

    /**
     * An item's metadata fields.
     *
     * @param lenient Reads a field that does not parse as unset instead of failing, for an item
     *                listed as one that cannot be read.
     */
    private record MetaFields(Map<String, String> meta, boolean lenient) {

        QueueItemState state() {
            try {
                return QueueItemState.valueOf(meta.getOrDefault("state", QueueItemState.READY.name()));
            } catch (IllegalArgumentException e) {
                if (lenient) {
                    return QueueItemState.READY;
                }
                throw e;
            }
        }

        long number(String field) {
            String value = meta.get(field);
            try {
                return value == null || value.isBlank() ? 0L : Long.parseLong(value);
            } catch (NumberFormatException e) {
                if (lenient) {
                    return 0L;
                }
                throw e;
            }
        }

        String text(String field) {
            return blankToNull(meta.get(field));
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private long readFirstScore(Jedis jedis, String zsetKey) {
        List<redis.clients.jedis.resps.Tuple> tuples = jedis.zrangeWithScores(zsetKey, 0, 0);
        if (tuples.isEmpty()) {
            return 0L;
        }
        return (long) tuples.getFirst().getScore();
    }

    private String keyPrefix() {
        return queueKey + ':';
    }

    private String payloadKey(String uid) {
        return keyPrefix() + uid + ":payload";
    }

    private String metaKey(String uid) {
        return keyPrefix() + uid + ":meta";
    }

    private String createdKey() {
        return queueKey + ":created";
    }

    private String readyKey() {
        return queueKey + ":ready";
    }

    private String claimedKey() {
        return queueKey + ":claimed";
    }

    private String deadKey() {
        return queueKey + ":dead";
    }

    private String idKey() {
        return queueKey + ":id";
    }
}
