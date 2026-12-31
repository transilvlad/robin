package com.mimecast.robin.queue;

import com.google.common.net.InternetDomainName;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.smtp.security.DistributedRedis;
import com.mimecast.robin.smtp.security.SharedLimitStore;
import com.mimecast.robin.smtp.session.Session;
import com.mimecast.robin.smtp.transaction.Transaction;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Nonblocking leases for queued destination work.
 * <p>With a shared limit store the leases are shared by every node; while the store cannot be
 * reached, and without one, they are process-local. Deliveries admitted while it could not be
 * reached hold no shared slot, so they count against the shared limit on their node until they end.
 * <p>A destination whose last delivery got no reply from its server, not even its greeting, such
 * as a connection or greeting timeout, is failing: one delivery at a time tries it, on each node,
 * and the other attempts are suspended without being tried, until a delivery gets a reply. So a
 * destination that is down holds one worker, not all of them, whatever the concurrency limit.
 * <p>Recipient domains are also grouped by mail provider, the registrable domain of the MX host
 * that answered their deliveries, such as {@code outlook.com} for every domain hosted by Microsoft
 * 365. A provider is failing once deliveries to two of its domains got no reply within a minute of
 * each other, from addresses that answered for the provider before, and none of its domains
 * replied since; then it is tried by one delivery at a time too, whichever domain it is for, and
 * stays failing while those get no reply. So a provider that is down holds one worker however many
 * domains it hosts, while a single dead server at a provider fails only its own domain. A domain
 * whose MX names a provider's host that never answered, as a sender may set up to have the
 * provider's other domains suspended, fails only itself.
 * <p>Before any of its deliveries has failed, a destination that stopped answering is bounded too:
 * deliveries that started over a second after its last reply, a greeting to one still running
 * included, wait on it, and at most a share of the workers may wait on one destination, so mail to
 * other destinations keeps workers even then. One that keeps answering is not bounded, so a single
 * relay host can still use every worker, and nor is one whose deliveries are slow but got their
 * greeting. Nor are local deliveries through pooled LMTP, Dovecot LDA or Stalwart, which do not
 * report their server's replies as they come.
 */
final class DestinationConcurrency {
    private static final Logger log = LogManager.getLogger(DestinationConcurrency.class);

    private final int maximum;
    private final int deferSeconds;
    private final SharedLimitStore shared;
    // Most deliveries a destination or provider may hold while it gives no reply, 0 for no bound.
    private final int silentLimit;
    // Start times of the deliveries running to each destination, or provider where known.
    private final Map<String, TreeMap<Long, Integer>> running = new HashMap<>();
    // When each destination and provider last replied.
    private final Map<String, Long> lastReply = new HashMap<>();
    private final Map<String, Integer> active = new HashMap<>();
    // Of those, the deliveries admitted without a shared slot, while Redis could not be reached.
    private final Map<String, Integer> unshared = new HashMap<>();
    // Failing destinations and providers, with their last delivery that got no reply.
    private final Map<String, Failure> failing = new HashMap<>();
    // Deliveries trying failing destinations and providers.
    private final Map<String, Set<Lease>> probing = new HashMap<>();
    // How long a delivery trying a failing destination may run before it is treated as hung, 0 for ever.
    private final long maxProbeSeconds;
    // The provider of each MX destination, learned from its deliveries, least recently used first.
    private final Map<String, String> providers = lruMap();
    // The provider of each server address that answered a delivery, least recently used first.
    private final Map<String, String> answering = lruMap();
    // Destinations of each provider whose last delivery got no reply, since it last replied, with when.
    private final Map<String, Map<String, Long>> silent = new HashMap<>();
    // Times each item, by UID, was deferred in a row since it was last admitted, with when the last was.
    private final Map<String, Deferrals> deferrals = lruMap();
    private long nextSweep;
    private long nextDeferralSweep;

    // A destination not tried for this long is no longer remembered as failing.
    static final long FAILING_MEMORY_SECONDS = 3600;
    private static final long SWEEP_SECONDS = 60;
    // Deliveries started this long after their destination's last reply wait on it.
    private static final long REPLY_WAIT_SECONDS = 2;
    // Destinations whose provider is remembered, and items whose deferrals are.
    static final int MAX_PROVIDER_DESTINATIONS = 100_000;
    // Domains of a provider that must get no reply for the provider to be failing.
    private static final int SILENT_DOMAINS_FOR_PROVIDER = 2;
    // How close together those must get no reply: a provider that is down fails its domains at
    // once, while dead servers of unrelated customers at a hosting provider fail them apart.
    static final long SILENT_DOMAINS_WINDOW_SECONDS = 60;
    // Protocols whose deliveries do not report their server's replies, as RelayDequeue delivers them.
    private static final Set<String> UNREPORTED_PROTOCOLS = Set.of("lmtp", "dovecot-lda", "stalwart-direct", "s3");
    // Longest an attempt is deferred, unless destinationDeferSeconds is longer.
    static final long MAX_DEFER_SECONDS = 300;

    private record Failure(long since, String error) {}

    private record Deferrals(int count, long last) {}

    // The MX host a delivery's server answered as, and its address.
    private record Server(String host, String address) {}

    // Whether a delivery got a reply from its server.
    private enum Reply { ANSWERED, UNANSWERED, UNKNOWN }

    DestinationConcurrency(int maximum, int deferSeconds) {
        this(maximum, deferSeconds, null);
    }

    DestinationConcurrency(int maximum, int deferSeconds, SharedLimitStore shared) {
        this(maximum, deferSeconds, shared, 0);
    }

    DestinationConcurrency(int maximum, int deferSeconds, SharedLimitStore shared, int silentLimit) {
        this(maximum, deferSeconds, shared, silentLimit, 0);
    }

    DestinationConcurrency(int maximum, int deferSeconds, SharedLimitStore shared, int silentLimit,
                           long maxProbeSeconds) {
        if (maximum < 0 || deferSeconds <= 0 || silentLimit < 0) {
            throw new IllegalArgumentException("Invalid destination concurrency limits");
        }
        this.maximum = maximum;
        this.deferSeconds = deferSeconds;
        this.shared = shared;
        this.silentLimit = silentLimit;
        this.maxProbeSeconds = Math.max(0, maxProbeSeconds);
    }

    private static <V> Map<String, V> lruMap() {
        return new LinkedHashMap<>(16, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<String, V> eldest) {
                return size() > MAX_PROVIDER_DESTINATIONS;
            }
        };
    }

    /**
     * @param workers            Delivery worker threads.
     * @param maxDeliverySeconds How long a delivery may run before it is treated as hung.
     */
    static DestinationConcurrency fromConfig(int workers, long maxDeliverySeconds) {
        var config = Config.getServer().getQueue().getMap();
        return new DestinationConcurrency(integer(config, "maxConcurrentPerDestination", 0),
                integer(config, "destinationDeferSeconds", 5), SharedLimitStore.get(),
                silentLimit(workers, share(config, "maxSilentDestinationShare", 0.5)), maxDeliverySeconds);
    }

    /**
     * Describes the limits in force, as parsed from the configuration, for the startup log.
     */
    String settings() {
        return "maxConcurrentPerDestination=" + maximum + ", destinationDeferSeconds=" + deferSeconds
                + ", silentDestinationLimit=" + silentLimit + ", maxDeliverySeconds=" + maxProbeSeconds;
    }

    /**
     * Gets the most deliveries a destination giving no reply may hold.
     *
     * @return The workers' share, at least one, or 0 for no bound when the share is all of them.
     */
    static int silentLimit(int workers, double share) {
        return share >= 1 ? 0 : Math.max(1, (int) Math.floor(workers * share));
    }

    private static double share(Map<String, Object> config, String key, double fallback) {
        if (!config.containsKey(key)) return fallback;
        Object value = config.get(key);
        double share;
        try {
            share = new BigDecimal(String.valueOf(value)).doubleValue();
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Destination share must be a number: " + key, e);
        }
        if (!(share > 0 && share <= 1)) {
            throw new IllegalArgumentException("Destination share must be above 0 and at most 1: " + key);
        }
        return share;
    }

    private static int integer(Map<String, Object> config, String key, int fallback) {
        if (!config.containsKey(key)) return fallback;
        Object value = config.get(key);
        if (value == null) throw new IllegalArgumentException("Null destination limit: " + key);
        try {
            return new BigDecimal(value.toString()).intValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
            throw new IllegalArgumentException("Destination limit must be an exact integer: " + key, e);
        }
    }

    /**
     * Gets the temporary failure to record for an attempt that should be suspended, without being
     * tried, because its destination is failing and another delivery is already trying it.
     *
     * @return The reply to record, naming the destination's last error, or empty to try the attempt.
     */
    synchronized Optional<String> suspension(QueueItem<RelaySession> item, long now, long maximumAge) {
        if (isExpired(item, now, maximumAge) || item.getPayload() == null || item.getPayload().getSession() == null) {
            return Optional.empty();
        }
        for (String key : healthKeys(keys(item.getPayload()))) {
            if (isFailing(key, now) && isProbed(key, now)) {
                return Optional.of("451 4.4.1 Destination not responding: " + failing.get(key).error());
            }
        }
        return Optional.empty();
    }

    /**
     * @return The destinations, and the providers of those whose provider is known.
     */
    private Set<String> healthKeys(Set<String> destinations) {
        Set<String> keys = new LinkedHashSet<>(destinations);
        for (String destination : destinations) {
            String provider = providers.get(destination);
            if (provider != null) keys.add(provider);
        }
        return keys;
    }

    /**
     * Checks whether a delivery is trying a failing destination or provider.
     * <p>One running past {@code maxDeliverySeconds} is hung: it is treated as failed and stops
     * holding the destination, so the next attempt tries it.
     */
    private boolean isProbed(String key, long now) {
        Set<Lease> leases = probing.get(key);
        if (leases == null) {
            return false;
        }
        if (maxProbeSeconds > 0 && leases.removeIf(lease -> now - lease.started >= maxProbeSeconds)) {
            Failure failure = failing.get(key);
            if (failure != null) {
                failing.put(key, new Failure(now, failure.error()));
            }
            log.warn("A delivery trying queue destination {} ran past maxDeliverySeconds={}; it is treated as "
                    + "failed and the next attempt tries the destination", key, maxProbeSeconds);
        }
        if (leases.isEmpty()) {
            probing.remove(key);
            return false;
        }
        return true;
    }

    private boolean isFailing(String key, long now) {
        Failure failure = failing.get(key);
        if (failure != null && now - failure.since() >= FAILING_MEMORY_SECONDS) {
            failing.remove(key);
            return false;
        }
        return failure != null;
    }

    /**
     * Takes a lease for an attempt, or none when its destination is saturated or gives no reply yet.
     * <p>The shared limit store is called without holding this object's lock, so a slow Redis holds
     * up only this call, not the replies and lease closes of running deliveries.
     */
    Optional<Lease> tryAcquire(QueueItem<RelaySession> item, long now, long maximumAge) {
        Optional<Lease> lease = acquire(item, now, maximumAge);
        if (lease.isPresent()) {
            synchronized (this) {
                deferrals.remove(item.getUid());
            }
        }
        return lease;
    }

    private Optional<Lease> acquire(QueueItem<RelaySession> item, long now, long maximumAge) {
        Set<String> keys;
        Set<String> groups;
        Map<String, Integer> slots = new HashMap<>();
        synchronized (this) {
            if (isExpired(item, now, maximumAge) || item.getPayload() == null || item.getPayload().getSession() == null) {
                return Optional.of(new Lease(Set.of(), Set.of(), Set.of(), now, Set.of(), null));
            }
            keys = keys(item.getPayload());
            groups = groups(item.getPayload(), keys);
            if (groups.stream().anyMatch(this::isSilentAndFull)) {
                return Optional.empty();
            }
            if (maximum == 0) {
                return Optional.of(probe(keys, groups, now, Set.of(), null));
            }
            if (shared == null) {
                return acquireLocally(keys, groups, now);
            }
            for (String key : keys) {
                // Deliveries this node admitted while Redis was unreachable hold no shared slot, so they
                // take from the shared limit until they end.
                int free = maximum - unshared.getOrDefault(key, 0);
                if (free <= 0) return Optional.empty();
                slots.put("destination:" + key, free);
            }
        }
        String leaseId;
        try {
            leaseId = shared.acquire(slots);
        } catch (DistributedRedis.Unavailable e) {
            // The outage is logged once by the shared Redis client.
            log.debug("Destination concurrency is process-local while shared limits are unavailable: {}",
                    e.getMessage());
            synchronized (this) {
                return acquireLocally(keys, groups, now);
            }
        }
        if (leaseId == null) return Optional.empty();
        synchronized (this) {
            // Counted here too, so this node's own limit holds its deliveries while Redis cannot be reached.
            keys.forEach(key -> active.merge(key, 1, Integer::sum));
            return Optional.of(probe(keys, groups, now, keys, leaseId));
        }
    }

    private Optional<Lease> acquireLocally(Set<String> keys, Set<String> groups, long now) {
        if (keys.stream().anyMatch(key -> active.getOrDefault(key, 0) >= maximum)) return Optional.empty();
        keys.forEach(key -> active.merge(key, 1, Integer::sum));
        keys.forEach(key -> unshared.merge(key, 1, Integer::sum));
        return Optional.of(probe(keys, groups, now, keys, null));
    }

    private Lease probe(Set<String> destinations, Set<String> groups, long now, Set<String> held,
                        String sharedLeaseId) {
        Set<String> probes = Set.copyOf(healthKeys(destinations).stream().filter(key -> isFailing(key, now)).toList());
        for (String group : groups) {
            running.computeIfAbsent(group, ignored -> new TreeMap<>()).merge(now, 1, Integer::sum);
        }
        Lease lease = new Lease(destinations, probes, groups, now, held, sharedLeaseId);
        probes.forEach(key -> probing.computeIfAbsent(key, ignored -> new HashSet<>()).add(lease));
        return lease;
    }

    /**
     * Gets why an attempt that got no lease is deferred.
     *
     * @return Its destination, or provider, gives no reply yet and holds its share of the workers,
     * or it holds its concurrency limit.
     */
    synchronized String deferReason(QueueItem<RelaySession> item) {
        if (item.getPayload() != null && item.getPayload().getSession() != null
                && groups(item.getPayload(), keys(item.getPayload())).stream().anyMatch(this::isSilentAndFull)) {
            return "Destination not replying yet";
        }
        return "Destination concurrency limit";
    }

    /**
     * @return Each destination's provider where known, or the destination itself, or none when the
     * delivery cannot report its server's replies.
     */
    private Set<String> groups(RelaySession relay, Set<String> destinations) {
        if (!reportsReplies(relay)) {
            return Set.of();
        }
        Set<String> groups = new LinkedHashSet<>();
        for (String destination : destinations) {
            groups.add(providers.getOrDefault(destination, destination));
        }
        return groups;
    }

    /**
     * Checks whether a delivery reports its server's replies as they come, so it can be bounded while
     * they give none. Pooled LMTP, Dovecot LDA, Stalwart and S3 deliveries do not talk to their server
     * through the item's session, so they never report one.
     */
    private static boolean reportsReplies(RelaySession relay) {
        String protocol = relay.getProtocol() == null ? "" : relay.getProtocol().toLowerCase(Locale.ROOT);
        return !UNREPORTED_PROTOCOLS.contains(protocol);
    }

    /**
     * Checks whether a destination or provider holds as many deliveries as it may while it gives no
     * reply: those started over a second after its last reply, which have had none since.
     */
    private boolean isSilentAndFull(String group) {
        TreeMap<Long, Integer> starts = running.get(group);
        if (silentLimit == 0 || starts == null) {
            return false;
        }
        Long replied = lastReply.get(group);
        var waiting = replied == null ? starts : starts.tailMap(replied + REPLY_WAIT_SECONDS, true);
        return waiting.values().stream().mapToInt(Integer::intValue).sum() >= silentLimit;
    }

    /**
     * Records whether a delivery got a reply from its destination.
     * <p>A delivery that failed without a reply marks its destinations failing, and its provider
     * once another of the provider's domains got no reply either; a delivery that got a reply
     * clears both. A delivery that failed before reaching a server, such as on DNS, changes
     * neither.
     *
     * @param answeredBy The server that last replied to the delivery, or null when none did or it is not known.
     */
    private synchronized void record(Set<String> destinations, RelayQueueWorkResult result, Server answeredBy,
                                     long now) {
        QueueMutation<RelaySession> outcome = result != null ? result.mutation() : null;
        if (outcome == null || destinations.isEmpty()) {
            return;
        }
        // A server tried earlier in the delivery, such as another MX, may have replied.
        Reply reply = answeredBy != null ? Reply.ANSWERED : reply(outcome);
        learnProvider(destinations, outcome, reply == Reply.ANSWERED ? answeredBy : null);
        if (now >= nextSweep) {
            // Forget destinations no longer tried, such as dead domains mail stopped going to.
            failing.values().removeIf(failure -> now - failure.since() >= FAILING_MEMORY_SECONDS);
            lastReply.values().removeIf(replied -> now - replied >= FAILING_MEMORY_SECONDS);
            silent.values().forEach(domains -> domains.values().removeIf(since -> now - since >= FAILING_MEMORY_SECONDS));
            silent.values().removeIf(Map::isEmpty);
            nextSweep = now + SWEEP_SECONDS;
        }
        for (String key : destinations) {
            String provider = providers.get(key);
            if (reply == Reply.UNANSWERED) {
                provider = silentProvider(key, outcome);
                boolean providerFailing = provider != null && recordSilent(provider, key, now, outcome.lastError());
                if (failing.put(key, new Failure(now, outcome.lastError())) == null && !providerFailing) {
                    log.warn("Queue destination {} is not responding ({}); it is tried by one delivery at a time "
                            + "until one gets a reply, and other attempts wait for their next retry", key,
                            outcome.lastError());
                }
            } else if (reply == Reply.ANSWERED) {
                answered(key, provider, now);
            }
        }
    }

    /**
     * Records a reply from a destination, which ends its being tried by one delivery at a time.
     *
     * @param provider The destination's provider, or null when it has none or it is not known.
     */
    private void answered(String key, String provider, long now) {
        lastReply.put(key, now);
        if (provider != null) {
            lastReply.put(provider, now);
        }
        if (failing.remove(key) != null) {
            log.info("Queue destination {} is responding again", key);
        }
        if (provider != null) {
            silent.remove(provider);
            if (failing.remove(provider) != null) {
                log.info("Mail provider {} is responding again", provider);
            }
        }
    }

    /**
     * Records a provider's domain that got no reply.
     * <p>One already failing stays failing: only one delivery at a time tries it then, and one
     * waiting on several dead MX hosts takes over a minute, so its domains no longer get no reply
     * within a minute of each other.
     *
     * @return True if the provider is failing.
     */
    private boolean recordSilent(String provider, String destination, long now, String error) {
        if (isFailing(provider, now)) {
            failing.put(provider, new Failure(now, error));
            return true;
        }
        Map<String, Long> domains = silent.computeIfAbsent(provider, ignored -> new LinkedHashMap<>());
        domains.remove(destination);
        domains.values().removeIf(since -> now - since >= SILENT_DOMAINS_WINDOW_SECONDS);
        domains.put(destination, now);
        while (domains.size() > SILENT_DOMAINS_FOR_PROVIDER) {
            domains.remove(domains.keySet().iterator().next());
        }
        if (domains.size() < SILENT_DOMAINS_FOR_PROVIDER) {
            return false;
        }
        if (failing.put(provider, new Failure(now, error)) == null) {
            log.warn("Mail provider {} is not responding ({}): its domains {} got no reply. It is tried by one "
                    + "delivery at a time until one gets a reply, and other attempts to its domains wait for their "
                    + "next retry", provider, error, domains.keySet());
        }
        return true;
    }

    /**
     * Learns the provider of an MX destination from the MX host that answered its delivery, and
     * remembers that host's address as answering for the provider.
     * <p>Only a server that answered is attributed: the MX host a domain names is chosen by whoever
     * owns the domain, who may name a provider's host that never answers mail, such as its web
     * server. When the delivery's session did not report which server answered, a delivered
     * message was answered by the last server it used.
     *
     * @param answeredBy The server that last replied, or null when none did or it is not known.
     */
    private void learnProvider(Set<String> destinations, QueueMutation<RelaySession> outcome, Server answeredBy) {
        RelaySession relay = mxRelay(outcome);
        if (relay == null) {
            return;
        }
        if (answeredBy == null && outcome.type() == QueueMutationType.ACK) {
            answeredBy = new Server(relay.getSession().getFriendRdns(), relay.getSession().getFriendAddr());
        }
        String provider = providerOf(answeredBy);
        if (provider == null) {
            return;
        }
        if (answeredBy.address() != null && !answeredBy.address().isBlank()) {
            answering.put(answeredBy.address(), provider);
        }
        for (String destination : destinations) {
            if (destination.startsWith("mx-domain:")) {
                providers.put(destination, provider);
            }
        }
    }

    /**
     * @return The provider a server that answered belongs to, or null when its host name is not known.
     */
    private static String providerOf(Server answeredBy) {
        return answeredBy == null || answeredBy.host() == null || answeredBy.host().isBlank() ? null
                : "mx-provider:" + provider(answeredBy.host());
    }

    /**
     * Gets the provider a delivery that got no reply counts against: that of the address it last
     * tried, when that address answered for a provider before, as a provider's mail servers do
     * until it goes down. The destination is then grouped with that provider.
     *
     * @return The provider, or null when the address never answered.
     */
    private String silentProvider(String destination, QueueMutation<RelaySession> outcome) {
        RelaySession relay = mxRelay(outcome);
        String address = relay != null ? relay.getSession().getFriendAddr() : null;
        String provider = address != null ? answering.get(address) : null;
        if (provider != null && destination.startsWith("mx-domain:")) {
            providers.put(destination, provider);
        }
        return provider;
    }

    private static RelaySession mxRelay(QueueMutation<RelaySession> outcome) {
        RelaySession relay = outcome.item() != null ? outcome.item().getPayload() : null;
        return relay != null && relay.getSession() != null && "mx".equalsIgnoreCase(relay.getProtocol()) ? relay : null;
    }

    /**
     * Gets the provider of an MX host: its registrable domain, or the host itself when it has none.
     */
    static String provider(String host) {
        String name = host.trim().toLowerCase(Locale.ROOT);
        while (name.endsWith(".")) name = name.substring(0, name.length() - 1);
        try {
            InternetDomainName domain = InternetDomainName.from(name);
            if (domain.isUnderPublicSuffix()) {
                return domain.topPrivateDomain().toString();
            }
        } catch (IllegalArgumentException | IllegalStateException e) {
            // Not a domain name: the host stands for itself.
        }
        return name;
    }

    /**
     * Checks whether a delivery got a reply from its server.
     * <p>It got none when its reason is a {@code 101} connection error and the session holds no
     * reply, not even the greeting: a connection error after the server replied, such as a reset or
     * a read timeout while sending a large message, says nothing about the destination being down.
     * A failure before reaching any server, such as on DNS, says nothing either way, and neither
     * does an outcome the queue gave without trying one.
     */
    private static Reply reply(QueueMutation<RelaySession> outcome) {
        if (outcome.type() == QueueMutationType.ACK) {
            return Reply.ANSWERED;
        }
        RelaySession relay = outcome.item() != null ? outcome.item().getPayload() : null;
        if (relay != null && relay.getSession() != null) {
            var transactions = relay.getSession().getSessionTransactionList();
            // An outcome the queue gave itself, as for an expired item or one owing only notifications,
            // came from no server.
            if (transactions.getTransactions().stream().anyMatch(transaction -> "QUEUE".equals(transaction.getCommand()))) {
                return Reply.UNKNOWN;
            }
            boolean replied = !transactions.getEnvelopes().isEmpty() || transactions.getTransactions().stream()
                    .anyMatch(transaction -> !"DNS".equals(transaction.getCommand()) && !isConnectionError(transaction));
            if (replied) {
                return Reply.ANSWERED;
            }
        }
        return outcome.lastError() != null && outcome.lastError().startsWith("101 ") ? Reply.UNANSWERED : Reply.UNKNOWN;
    }

    private static boolean isConnectionError(Transaction transaction) {
        return transaction.getResponse() != null && transaction.getResponse().startsWith("101 ");
    }

    synchronized int failingDestinations() { return failing.size(); }

    synchronized boolean isFailing(String key) { return failing.containsKey(key); }

    static boolean isExpired(QueueItem<RelaySession> item, long now, long maximumAge) {
        return maximumAge > 0 && now - item.getCreatedAtEpochSeconds() >= maximumAge;
    }

    /**
     * Puts off an attempt that got no lease, without trying it or writing its payload again.
     * <p>Each time an item is deferred in a row it waits twice as long as the last time, from
     * {@code destinationDeferSeconds} up to {@value #MAX_DEFER_SECONDS} seconds, less up to half at
     * random, until it is admitted. So a backlog for a destination that stays saturated, or gives no
     * reply, is claimed and put off a few times in five minutes, not every few seconds, and comes
     * back spread out rather than all at once; while each item newly put off, as the rest of a claim
     * batch for a destination that is busy only a moment, waits the shortest wait. An item whose
     * next wait would reach its maximum age waits the shortest wait too, so it is still tried as
     * often before it expires.
     */
    QueueMutation<RelaySession> defer(QueueItem<RelaySession> item, long now, long maximumAge, String reason) {
        long delay = deferDelay(item, now);
        if (maximumAge > 0) {
            long remaining = maximumAge - Math.max(0, now - item.getCreatedAtEpochSeconds());
            if (remaining <= 0) throw new IllegalStateException("Expired queue item must be processed, not deferred");
            delay = Math.min(delay >= remaining ? deferSeconds : delay, remaining);
        }
        long due;
        try {
            due = Math.addExact(now, delay);
        } catch (ArithmeticException e) {
            due = Long.MAX_VALUE;
        }
        return QueueMutation.postpone(item, due, reason);
    }

    private synchronized long deferDelay(QueueItem<RelaySession> item, long now) {
        if (now >= nextDeferralSweep) {
            long longest = Math.max(deferSeconds, MAX_DEFER_SECONDS);
            deferrals.values().removeIf(deferred -> now - deferred.last() > 2 * longest);
            nextDeferralSweep = now + SWEEP_SECONDS;
        }
        Deferrals deferred = deferrals.get(item.getUid());
        int count = deferred != null ? deferred.count() : 0;
        deferrals.put(item.getUid(), new Deferrals(count + 1, now));
        long longest = Math.max(deferSeconds, MAX_DEFER_SECONDS);
        long delay = count >= 31 ? longest : Math.min(longest, (long) deferSeconds << count);
        if (delay <= deferSeconds) {
            return deferSeconds;
        }
        return Math.max(deferSeconds, delay - ThreadLocalRandom.current().nextLong(delay / 2 + 1));
    }

    private static Set<String> keys(RelaySession relay) {
        String protocol = relay.getProtocol() == null ? "" : relay.getProtocol().toLowerCase(Locale.ROOT);
        if (protocol.equals("dovecot-lda") || protocol.equals("stalwart-direct") || protocol.equals("s3")) {
            return Set.of("local:" + protocol);
        }
        Set<String> keys = new LinkedHashSet<>();
        var hosts = relay.getSession().getMx();
        // Classification must not prevent legacy route errors reaching delivery/DSN handling.
        if (hosts == null) return Set.of("unresolved:" + protocol);
        for (String host : hosts) {
            if (host == null) {
                keys.add("unresolved:" + protocol);
                continue;
            }
            String normalized = host.trim().toLowerCase(Locale.ROOT);
            while (normalized.endsWith(".")) normalized = normalized.substring(0, normalized.length() - 1);
            keys.add(protocol.equals("mx") ? "mx-domain:" + normalized
                    : "endpoint:" + normalized + ":" + relay.getSession().getPort());
        }
        return keys.isEmpty() ? Set.of("unresolved:" + protocol) : Set.copyOf(keys);
    }

    synchronized int activeDestinations() { return active.size(); }

    final class Lease implements AutoCloseable {
        private final Set<String> destinations;
        private final Set<String> probes;
        private final Set<String> groups;
        private long started;
        private final Set<String> keys;
        private final String sharedLeaseId;
        private Session listening;
        private Server answeredBy;
        private boolean closed;

        /**
         * @param destinations  Destinations the delivery goes to.
         * @param probes        Failing destinations and providers the delivery tries.
         * @param groups        Destinations, or their providers, the delivery runs to.
         * @param started       When the delivery was admitted, until a worker begins it.
         * @param keys          Process-local destinations held.
         * @param sharedLeaseId Shared lease held, or null.
         */
        private Lease(Set<String> destinations, Set<String> probes, Set<String> groups, long started,
                      Set<String> keys, String sharedLeaseId) {
            this.destinations = destinations;
            this.probes = probes;
            this.groups = groups;
            this.started = started;
            this.keys = keys;
            this.sharedLeaseId = sharedLeaseId;
        }

        /**
         * Records when a worker begins the delivery, which may wait for a free worker after it was
         * admitted, so it waits on its destination from then and not while it was not yet tried.
         */
        void begin(long now) {
            synchronized (DestinationConcurrency.this) {
                if (closed || now == started) return;
                for (String group : groups) {
                    TreeMap<Long, Integer> starts = running.get(group);
                    if (starts != null) {
                        starts.computeIfPresent(started, (ignored, count) -> count == 1 ? null : count - 1);
                        starts.merge(now, 1, Integer::sum);
                    }
                }
                started = now;
            }
        }

        /**
         * Has the delivery's session report when its server first replies, such as with its
         * greeting, so the delivery stops counting as giving no reply as soon as it gets one.
         */
        void listen(QueueItem<RelaySession> item) {
            if (item.getPayload() != null && item.getPayload().getSession() != null) {
                listening = item.getPayload().getSession();
                listening.setReplyListener(() -> replied(Instant.now().getEpochSecond()));
            }
        }

        /**
         * Records that the delivery's server replied while the delivery runs, and which one, as
         * the session it listens to names the server it is trying.
         * <p>A destination that was failing, or the provider of the server that replied, is tried by
         * other deliveries again from now, not once this one has sent its message.
         */
        void replied(long now) {
            synchronized (DestinationConcurrency.this) {
                if (closed) return;
                answeredBy = listening != null ? new Server(listening.getFriendRdns(), listening.getFriendAddr())
                        : new Server(null, null);
                for (String group : groups) {
                    lastReply.merge(group, now, Math::max);
                }
                String provider = providerOf(answeredBy);
                for (String destination : destinations) {
                    answered(destination, destination.startsWith("mx-domain:") ? provider : null, now);
                }
            }
        }

        /**
         * Records whether the delivery got a reply from its destination.
         */
        void record(RelayQueueWorkResult result, long now) {
            Server server;
            synchronized (DestinationConcurrency.this) {
                server = answeredBy;
            }
            DestinationConcurrency.this.record(destinations, result, server, now);
        }

        @Override public void close() {
            synchronized (DestinationConcurrency.this) {
                if (closed) return;
                closed = true;
                for (String key : keys) {
                    active.computeIfPresent(key, (ignored, count) -> count == 1 ? null : count - 1);
                    if (sharedLeaseId == null) {
                        unshared.computeIfPresent(key, (ignored, count) -> count == 1 ? null : count - 1);
                    }
                }
                for (String key : probes) {
                    probing.computeIfPresent(key, (ignored, leases) -> {
                        leases.remove(this);
                        return leases.isEmpty() ? null : leases;
                    });
                }
                for (String group : groups) {
                    TreeMap<Long, Integer> starts = running.get(group);
                    if (starts != null) {
                        starts.computeIfPresent(started, (ignored, count) -> count == 1 ? null : count - 1);
                        if (starts.isEmpty()) running.remove(group);
                    }
                }
            }
            if (listening != null) listening.setReplyListener(null);
            if (sharedLeaseId != null) shared.release(sharedLeaseId);
        }
    }
}
