package com.mimecast.robin.queue;

import com.google.common.net.InternetDomainName;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.smtp.security.DistributedRedis;
import com.mimecast.robin.smtp.security.SharedLimitStore;
import com.mimecast.robin.smtp.transaction.Transaction;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Nonblocking leases for queued destination work.
 * <p>With a shared limit store the leases are shared by every node; while the store cannot be
 * reached, and without one, they are process-local.
 * <p>A destination whose last delivery got no reply from its server, not even its greeting, such
 * as a connection or greeting timeout, is failing: one delivery at a time tries it, on each node,
 * and the other attempts are suspended without being tried, until a delivery gets a reply. So a
 * destination that is down holds one worker, not all of them, whatever the concurrency limit.
 * <p>Recipient domains are also grouped by mail provider, the registrable domain of the MX host
 * their deliveries used, such as {@code outlook.com} for every domain hosted by Microsoft 365. A
 * provider is failing once deliveries to two of its domains got no reply within a minute of each
 * other, and none of its domains replied since; then it is tried by one delivery at a time too,
 * whichever domain it is for, and stays failing while those get no reply. So a provider that is
 * down holds one worker however many domains it hosts, while a single dead server at a provider
 * fails only its own domain.
 */
final class DestinationConcurrency {
    private static final Logger log = LogManager.getLogger(DestinationConcurrency.class);

    private final int maximum;
    private final int deferSeconds;
    private final SharedLimitStore shared;
    private final Map<String, Integer> active = new HashMap<>();
    // Failing destinations and providers, with their last delivery that got no reply.
    private final Map<String, Failure> failing = new HashMap<>();
    // Deliveries trying failing destinations and providers.
    private final Map<String, Integer> probing = new HashMap<>();
    // The provider of each MX destination, learned from its deliveries, least recently used first.
    private final Map<String, String> providers = new LinkedHashMap<>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > MAX_PROVIDER_DESTINATIONS;
        }
    };
    // Destinations of each provider whose last delivery got no reply, since it last replied, with when.
    private final Map<String, Map<String, Long>> silent = new HashMap<>();
    private long nextSweep;

    // A destination not tried for this long is no longer remembered as failing.
    static final long FAILING_MEMORY_SECONDS = 3600;
    private static final long SWEEP_SECONDS = 60;
    // Destinations whose provider is remembered.
    static final int MAX_PROVIDER_DESTINATIONS = 100_000;
    // Domains of a provider that must get no reply for the provider to be failing.
    private static final int SILENT_DOMAINS_FOR_PROVIDER = 2;
    // How close together those must get no reply: a provider that is down fails its domains at
    // once, while dead servers of unrelated customers at a hosting provider fail them apart.
    static final long SILENT_DOMAINS_WINDOW_SECONDS = 60;

    private record Failure(long since, String error) {}

    // Whether a delivery got a reply from its server.
    private enum Reply { ANSWERED, UNANSWERED, UNKNOWN }

    DestinationConcurrency(int maximum, int deferSeconds) {
        this(maximum, deferSeconds, null);
    }

    DestinationConcurrency(int maximum, int deferSeconds, SharedLimitStore shared) {
        if (maximum < 0 || deferSeconds <= 0) throw new IllegalArgumentException("Invalid destination concurrency limits");
        this.maximum = maximum;
        this.deferSeconds = deferSeconds;
        this.shared = shared;
    }

    static DestinationConcurrency fromConfig() {
        var config = Config.getServer().getQueue().getMap();
        return new DestinationConcurrency(integer(config, "maxConcurrentPerDestination", 0),
                integer(config, "destinationDeferSeconds", 5), SharedLimitStore.get());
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
            if (isFailing(key, now) && probing.getOrDefault(key, 0) > 0) {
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

    private boolean isFailing(String key, long now) {
        Failure failure = failing.get(key);
        if (failure != null && now - failure.since() >= FAILING_MEMORY_SECONDS) {
            failing.remove(key);
            return false;
        }
        return failure != null;
    }

    synchronized Optional<Lease> tryAcquire(QueueItem<RelaySession> item, long now, long maximumAge) {
        if (isExpired(item, now, maximumAge) || item.getPayload() == null || item.getPayload().getSession() == null) {
            return Optional.of(new Lease(Set.of(), Set.of(), Set.of(), null));
        }
        Set<String> keys = keys(item.getPayload());
        Set<String> probes = Set.copyOf(healthKeys(keys).stream().filter(key -> isFailing(key, now)).toList());
        if (maximum == 0) {
            return Optional.of(probe(keys, probes, Set.of(), null));
        }
        if (shared != null) {
            try {
                Map<String, Integer> slots = new HashMap<>();
                keys.forEach(key -> slots.put("destination:" + key, maximum));
                String leaseId = shared.acquire(slots);
                if (leaseId == null) return Optional.empty();
                // Counted here too, so this node's own limit holds its deliveries while Redis cannot be reached.
                keys.forEach(key -> active.merge(key, 1, Integer::sum));
                return Optional.of(probe(keys, probes, keys, leaseId));
            } catch (DistributedRedis.Unavailable e) {
                // The outage is logged once by the shared Redis client.
                log.debug("Destination concurrency is process-local while shared limits are unavailable: {}",
                        e.getMessage());
            }
        }
        if (keys.stream().anyMatch(key -> active.getOrDefault(key, 0) >= maximum)) return Optional.empty();
        keys.forEach(key -> active.merge(key, 1, Integer::sum));
        return Optional.of(probe(keys, probes, keys, null));
    }

    private Lease probe(Set<String> destinations, Set<String> probes, Set<String> held, String sharedLeaseId) {
        probes.forEach(key -> probing.merge(key, 1, Integer::sum));
        return new Lease(destinations, probes, held, sharedLeaseId);
    }

    /**
     * Records whether a delivery got a reply from its destination.
     * <p>A delivery that failed without a reply marks its destinations failing, and its provider
     * once another of the provider's domains got no reply either; a delivery that got a reply
     * clears both. A delivery that failed before reaching a server, such as on DNS, changes
     * neither.
     */
    private synchronized void record(Set<String> destinations, RelayQueueWorkResult result, long now) {
        QueueMutation<RelaySession> outcome = result != null ? result.mutation() : null;
        if (outcome == null || destinations.isEmpty()) {
            return;
        }
        learnProvider(destinations, outcome);
        Reply reply = reply(outcome);
        if (now >= nextSweep) {
            // Forget destinations no longer tried, such as dead domains mail stopped going to.
            failing.values().removeIf(failure -> now - failure.since() >= FAILING_MEMORY_SECONDS);
            silent.values().forEach(domains -> domains.values().removeIf(since -> now - since >= FAILING_MEMORY_SECONDS));
            silent.values().removeIf(Map::isEmpty);
            nextSweep = now + SWEEP_SECONDS;
        }
        for (String key : destinations) {
            String provider = providers.get(key);
            if (reply == Reply.UNANSWERED) {
                boolean providerFailing = provider != null && recordSilent(provider, key, now, outcome.lastError());
                if (failing.put(key, new Failure(now, outcome.lastError())) == null && !providerFailing) {
                    log.warn("Queue destination {} is not responding ({}); it is tried by one delivery at a time "
                            + "until one gets a reply, and other attempts wait for their next retry", key,
                            outcome.lastError());
                }
            } else if (reply == Reply.ANSWERED) {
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
     * Learns the provider of an MX destination from the MX host its delivery used.
     */
    private void learnProvider(Set<String> destinations, QueueMutation<RelaySession> outcome) {
        RelaySession relay = outcome.item() != null ? outcome.item().getPayload() : null;
        if (relay == null || relay.getSession() == null || !"mx".equalsIgnoreCase(relay.getProtocol())) {
            return;
        }
        String host = relay.getSession().getFriendRdns();
        if (host == null || host.isBlank()) {
            return;
        }
        String provider = "mx-provider:" + provider(host);
        for (String destination : destinations) {
            if (destination.startsWith("mx-domain:")) {
                providers.put(destination, provider);
            }
        }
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
     * A failure before reaching any server, such as on DNS, says nothing either way.
     */
    private static Reply reply(QueueMutation<RelaySession> outcome) {
        if (outcome.type() == QueueMutationType.ACK) {
            return Reply.ANSWERED;
        }
        RelaySession relay = outcome.item() != null ? outcome.item().getPayload() : null;
        if (relay != null && relay.getSession() != null) {
            var transactions = relay.getSession().getSessionTransactionList();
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

    QueueMutation<RelaySession> defer(QueueItem<RelaySession> item, long now, long maximumAge, String reason) {
        long delay = deferSeconds;
        if (maximumAge > 0) {
            long remaining = maximumAge - Math.max(0, now - item.getCreatedAtEpochSeconds());
            if (remaining <= 0) throw new IllegalStateException("Expired queue item must be processed, not deferred");
            delay = Math.min(delay, remaining);
        }
        long due;
        try {
            due = Math.addExact(now, delay);
        } catch (ArithmeticException e) {
            due = Long.MAX_VALUE;
        }
        return QueueMutation.reschedule(item, due, reason);
    }

    private static Set<String> keys(RelaySession relay) {
        String protocol = relay.getProtocol() == null ? "" : relay.getProtocol().toLowerCase(Locale.ROOT);
        if (protocol.equals("dovecot-lda") || protocol.equals("stalwart-direct")) {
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
        private final Set<String> keys;
        private final String sharedLeaseId;
        private boolean closed;

        /**
         * @param destinations  Destinations the delivery goes to.
         * @param probes        Failing destinations the delivery tries.
         * @param keys          Process-local destinations held.
         * @param sharedLeaseId Shared lease held, or null.
         */
        private Lease(Set<String> destinations, Set<String> probes, Set<String> keys, String sharedLeaseId) {
            this.destinations = destinations;
            this.probes = probes;
            this.keys = keys;
            this.sharedLeaseId = sharedLeaseId;
        }

        /**
         * Records whether the delivery got a reply from its destination.
         */
        void record(RelayQueueWorkResult result, long now) {
            DestinationConcurrency.this.record(destinations, result, now);
        }

        @Override public void close() {
            synchronized (DestinationConcurrency.this) {
                if (closed) return;
                closed = true;
                for (String key : keys) {
                    active.computeIfPresent(key, (ignored, count) -> count == 1 ? null : count - 1);
                }
                for (String key : probes) {
                    probing.computeIfPresent(key, (ignored, count) -> count == 1 ? null : count - 1);
                }
            }
            if (sharedLeaseId != null) shared.release(sharedLeaseId);
        }
    }
}
