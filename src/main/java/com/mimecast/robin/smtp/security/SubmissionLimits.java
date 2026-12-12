package com.mimecast.robin.smtp.security;

import com.mimecast.robin.config.BasicConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.smtp.SmtpResponses;
import com.mimecast.robin.smtp.connection.Connection;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Authenticated principal/domain quotas, independent of peer IP.
 * Attempts and uploaded bytes consume budget even if the transaction later fails.
 * <p>With a shared limit store the budgets and concurrent sessions are shared by every node; while
 * the store cannot be reached, and without one, they are process-local.
 * <p>Failed logins are counted per name the client gave, which may be made up, so each node counts
 * at most {@code capacity} names a window in the shared store, and the failures of further names
 * on its own, in its bounded map. A flood of made-up names then cannot fill Redis, but an account
 * first attacked after one is locked per node, not across the cluster, until the window ends.
 */
public final class SubmissionLimits {
    private static final Logger log = LogManager.getLogger(SubmissionLimits.class);
    private static final SubmissionLimits INSTANCE = new SubmissionLimits(System::nanoTime, 10000, SharedLimitStore::get);
    // Uploaded bytes are reserved from a shared budget in blocks of up to this size, not per write.
    private static final int SHARED_BYTE_BLOCK = 64 * 1024;

    public enum Resource { MESSAGES, RECIPIENTS, BYTES }

    public static final class QuotaException extends IOException {
        private QuotaException(String message) { super(message); }
        private QuotaException(String message, Throwable cause) { super(message, cause); }
    }

    private record Budget(long messages, long recipients, long bytes, long connections, long authFailures) {
        static Budget read(BasicConfig config, boolean account) {
            validateKeys(config, account ? Set.of("messages", "recipients", "bytes", "concurrentConnections", "authFailures")
                    : Set.of("messages", "recipients", "bytes", "concurrentConnections"));
            Budget result = new Budget(readLong(config, "messages", 0),
                    readLong(config, "recipients", 0), readLong(config, "bytes", 0),
                    readLong(config, "concurrentConnections", 0), readLong(config, "authFailures", 0));
            if (result.messages < 0 || result.recipients < 0 || result.bytes < 0
                    || result.connections < 0 || result.authFailures < 0) {
                throw new IllegalArgumentException("Submission limits must not be negative");
            }
            return result;
        }
        long maximum(Resource resource) {
            return switch (resource) {
                case MESSAGES -> messages;
                case RECIPIENTS -> recipients;
                case BYTES -> bytes;
            };
        }
    }

    private record Policy(boolean enabled, long windowNanos, Budget account, Budget domain) {
        static Policy read() {
            BasicConfig config = section(Config.getServer().getMap(), "submissionLimits");
            validateKeys(config, Set.of("enabled", "windowSeconds", "account", "domain"));
            long seconds = readLong(config, "windowSeconds", 3600);
            if (seconds <= 0 || seconds > TimeUnit.NANOSECONDS.toSeconds(Long.MAX_VALUE)) {
                throw new IllegalArgumentException("Invalid submission limit window");
            }
            Object enabled = config.getMap().getOrDefault("enabled", false);
            if (!Boolean.TRUE.equals(enabled) && !Boolean.FALSE.equals(enabled)) {
                throw new IllegalArgumentException("Submission limits enabled must be a boolean");
            }
            return new Policy(Boolean.TRUE.equals(enabled), TimeUnit.SECONDS.toNanos(seconds),
                    Budget.read(section(config.getMap(), "account"), true),
                    Budget.read(section(config.getMap(), "domain"), false));
        }
    }

    private static BasicConfig section(Map<?, ?> parent, String name) {
        if (!parent.containsKey(name)) return new BasicConfig(Map.of());
        if (!(parent.get(name) instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("Invalid submission limit section: " + name);
        }
        return new BasicConfig(map);
    }

    private static void validateKeys(BasicConfig config, Set<String> allowed) {
        for (Object key : config.getMap().keySet()) {
            if (!allowed.contains(key)) throw new IllegalArgumentException("Unknown submission limit key: " + key);
        }
    }

    private static long readLong(BasicConfig config, String name, long fallback) {
        if (!config.getMap().containsKey(name)) return fallback;
        Object value = config.getMap().get(name);
        if (value == null) throw new IllegalArgumentException("Null submission limit: " + name);
        try {
            return new BigDecimal(value.toString()).longValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
            throw new IllegalArgumentException("Submission limit must be an exact integer: " + name, e);
        }
    }

    private static final class Usage {
        long started;
        final long[] quantities = new long[Resource.values().length];
        long failures;
        final Set<String> connections = new HashSet<>();
        Usage(long started) { this.started = started; }
        void resetWindow(long now) {
            java.util.Arrays.fill(quantities, 0);
            failures = 0;
            started = now;
        }
    }

    private final LongSupplier clock;
    private final int capacity;
    private final Supplier<SharedLimitStore> shared;
    private final Map<String, Usage> usage = new HashMap<>();
    private final Map<String, Usage> failedAuthentication = new HashMap<>();
    private final Map<String, String> authenticatedSessions = new HashMap<>();
    // Shared session leases by session ID; a session admitted locally has none.
    private final Map<String, String> sharedSessions = new HashMap<>();
    // Names whose failed logins this node counts in the shared store, by when it began this window.
    private final Map<String, Long> sharedFailureNames = new HashMap<>();
    // When names counted on this node only may be logged again.
    private Long sharedFailureNamesLogAt;

    public SubmissionLimits(LongSupplier clock, int capacity) {
        this(clock, capacity, () -> null);
    }

    public SubmissionLimits(LongSupplier clock, int capacity, Supplier<SharedLimitStore> shared) {
        if (clock == null || capacity < 2 || shared == null) throw new IllegalArgumentException("Invalid quota tracker");
        this.clock = clock;
        this.capacity = capacity;
        this.shared = shared;
    }

    // The outage is logged once by the shared Redis client.
    private static void sharedUnavailable(DistributedRedis.Unavailable e) {
        log.debug("Submission limits are process-local while shared limits are unavailable: {}", e.getMessage());
    }

    private static long windowSeconds(Policy policy) {
        return Math.max(1, TimeUnit.NANOSECONDS.toSeconds(policy.windowNanos));
    }

    private Usage get(String key, Policy policy, long now) {
        return get(usage, key, policy, now);
    }

    private Usage get(Map<String, Usage> entries, String key, Policy policy, long now) {
        Usage result = entries.get(key);
        if (result == null) {
            if (entries.size() >= capacity) {
                entries.entrySet().removeIf(entry -> entry.getValue().connections.isEmpty()
                        && now - entry.getValue().started >= policy.windowNanos);
            }
            if (entries.size() >= capacity) throw new IllegalStateException("Submission quota tracking capacity exceeded");
            result = new Usage(now);
            entries.put(key, result);
        } else if (now - result.started >= policy.windowNanos) {
            result.resetWindow(now);
        }
        return result;
    }

    private static String normalize(String principal) {
        if (principal == null || principal.isBlank()) throw new IllegalArgumentException("Missing submission principal");
        return principal.trim().toLowerCase(Locale.ROOT);
    }

    private static String domain(String principal) {
        int at = principal.lastIndexOf('@');
        return at > 0 && at < principal.length() - 1 ? principal.substring(at + 1) : null;
    }

    public boolean canAuthenticate(String principal) {
        Policy policy = Policy.read();
        if (!policy.enabled || policy.account.authFailures == 0) return true;
        String key = normalize(principal);
        // Failures counted on this node: while the shared store was unavailable, or of names it does not count.
        if (!canAuthenticateLocally(key, policy)) return false;
        SharedLimitStore store = shared.get();
        if (store != null) {
            try {
                return store.count("submission:failures:" + key) < policy.account.authFailures;
            } catch (DistributedRedis.Unavailable e) {
                sharedUnavailable(e);
            }
        }
        return true;
    }

    private synchronized boolean canAuthenticateLocally(String key, Policy policy) {
        if (!failedAuthentication.containsKey(key)) return true;
        return get(failedAuthentication, key, policy, clock.getAsLong()).failures < policy.account.authFailures;
    }

    public void recordFailure(String principal) {
        Policy policy = Policy.read();
        if (!policy.enabled || policy.account.authFailures == 0) return;
        String key = normalize(principal);
        SharedLimitStore store = shared.get();
        if (store != null && sharesFailures(key, policy)) {
            try {
                store.charge(List.of(new SharedLimitStore.Charge("submission:failures:" + key, 1, 0)),
                        windowSeconds(policy));
                return;
            } catch (DistributedRedis.Unavailable e) {
                sharedUnavailable(e);
            }
        }
        recordFailureLocally(key, policy);
    }

    /**
     * Decides whether a name's failed logins are counted in the shared store: at most
     * {@code capacity} names a window from this node, so made-up names cannot fill Redis.
     */
    private synchronized boolean sharesFailures(String key, Policy policy) {
        long now = clock.getAsLong();
        Long began = sharedFailureNames.get(key);
        if (began != null && now - began < policy.windowNanos) return true;
        if (began == null && sharedFailureNames.size() >= capacity) {
            sharedFailureNames.values().removeIf(since -> now - since >= policy.windowNanos);
            if (sharedFailureNames.size() >= capacity) {
                if (sharedFailureNamesLogAt == null || now - sharedFailureNamesLogAt >= 0) {
                    sharedFailureNamesLogAt = now + policy.windowNanos;
                    log.warn("Failed logins for more than {} names within {} seconds; further names are counted "
                            + "on this node only", capacity, windowSeconds(policy));
                }
                return false;
            }
        }
        sharedFailureNames.put(key, now);
        return true;
    }

    private synchronized void recordFailureLocally(String key, Policy policy) {
        Usage account = get(failedAuthentication, key, policy, clock.getAsLong());
        if (account.failures < Long.MAX_VALUE) account.failures++;
    }

    public boolean admit(String principal, String sessionId) {
        if (sessionId == null || sessionId.isBlank()) throw new IllegalArgumentException("Missing submission session ID");
        Policy policy = Policy.read();
        if (!policy.enabled) return true;
        String accountKey = normalize(principal);
        synchronized (this) {
            String existing = authenticatedSessions.get(sessionId);
            if (existing != null) return existing.equals(accountKey);
            if (authenticatedSessions.size() >= capacity) {
                throw new IllegalStateException("Submission session tracking capacity exceeded");
            }
        }
        SharedLimitStore store = shared.get();
        if (store != null) {
            try {
                return admitShared(store, accountKey, sessionId, policy);
            } catch (DistributedRedis.Unavailable e) {
                sharedUnavailable(e);
            }
        }
        return admitLocally(accountKey, sessionId, policy);
    }

    private synchronized boolean admitLocally(String accountKey, String sessionId, Policy policy) {
        long now = clock.getAsLong();
        Usage account = get("account:" + accountKey, policy, now);
        String domainKey = domain(accountKey);
        Usage realm = domainKey == null ? null : get("domain:" + domainKey, policy, now);
        if ((policy.account.authFailures > 0 && !canAuthenticateLocally(accountKey, policy))
                || (policy.account.connections > 0 && account.connections.size() >= policy.account.connections)
                || (realm != null && policy.domain.connections > 0 && realm.connections.size() >= policy.domain.connections)) {
            return false;
        }
        track(accountKey, sessionId, policy);
        return true;
    }

    /**
     * Counts a session on this node, so this node's limits hold the sessions it has while the shared
     * store cannot be reached.
     */
    private synchronized void track(String accountKey, String sessionId, Policy policy) {
        long now = clock.getAsLong();
        Usage account = get("account:" + accountKey, policy, now);
        String domainKey = domain(accountKey);
        Usage realm = domainKey == null ? null : get("domain:" + domainKey, policy, now);
        account.connections.add(sessionId);
        if (realm != null) realm.connections.add(sessionId);
        authenticatedSessions.put(sessionId, accountKey);
    }

    /**
     * Admits a session against the slots shared by every node; the session itself is tracked here.
     */
    private boolean admitShared(SharedLimitStore store, String accountKey, String sessionId, Policy policy) {
        if (policy.account.authFailures > 0
                && (store.count("submission:failures:" + accountKey) >= policy.account.authFailures
                || !canAuthenticateLocally(accountKey, policy))) {
            return false;
        }
        Map<String, Integer> slots = new HashMap<>();
        if (policy.account.connections > 0) {
            slots.put("submission:account:" + accountKey, (int) Math.min(Integer.MAX_VALUE, policy.account.connections));
        }
        String domainKey = domain(accountKey);
        if (domainKey != null && policy.domain.connections > 0) {
            slots.put("submission:domain:" + domainKey, (int) Math.min(Integer.MAX_VALUE, policy.domain.connections));
        }
        String leaseId = slots.isEmpty() ? null : store.acquire(slots);
        if (!slots.isEmpty() && leaseId == null) return false;
        try {
            synchronized (this) {
                track(accountKey, sessionId, policy);
                if (leaseId != null) sharedSessions.put(sessionId, leaseId);
            }
        } catch (RuntimeException e) {
            // A session this node has no room to track is not admitted, so it must hold no shared slot.
            if (leaseId != null) store.release(leaseId);
            throw e;
        }
        return true;
    }

    public void release(String sessionId) {
        String leaseId;
        synchronized (this) {
            leaseId = sharedSessions.remove(sessionId);
            releaseLocally(sessionId);
        }
        SharedLimitStore store = shared.get();
        if (leaseId != null && store != null) store.release(leaseId);
    }

    private void releaseLocally(String sessionId) {
        String principal = authenticatedSessions.remove(sessionId);
        if (principal == null) return;
        Usage account = usage.get("account:" + principal);
        if (account != null) account.connections.remove(sessionId);
        Usage realm = usage.get("domain:" + domain(principal));
        if (realm != null) realm.connections.remove(sessionId);
    }

    public boolean consume(String principal, Resource resource, long amount) {
        return consume(principal, resource, amount, Policy.read());
    }

    private boolean consume(String principal, Resource resource, long amount, Policy policy) {
        return chargeBudget(principal, resource, amount, policy) != Charged.REFUSED;
    }

    // Where a charge went; only a shared charge can be given back.
    private enum Charged { SHARED, LOCAL, REFUSED }

    private Charged chargeBudget(String principal, Resource resource, long amount, Policy policy) {
        return chargeBudget(principal, resource, amount, amount, policy);
    }

    /**
     * @param amount      Amount charged to the shared budget.
     * @param localAmount Amount charged instead to this node's budget while the shared one cannot be
     *                    reached, as a local charge cannot be given back.
     */
    private Charged chargeBudget(String principal, Resource resource, long amount, long localAmount, Policy policy) {
        if (amount < 0 || localAmount < 0) throw new IllegalArgumentException("Negative quota charge");
        if (!policy.enabled) return Charged.LOCAL;
        String normalized = normalize(principal);
        SharedLimitStore store = shared.get();
        if (store != null) {
            try {
                List<SharedLimitStore.Charge> charges = sharedCharges(normalized, resource, amount, policy);
                return charges.isEmpty() || store.charge(charges, windowSeconds(policy)) ? Charged.SHARED : Charged.REFUSED;
            } catch (DistributedRedis.Unavailable e) {
                sharedUnavailable(e);
            }
        }
        return consumeLocally(normalized, resource, localAmount, policy) ? Charged.LOCAL : Charged.REFUSED;
    }

    /**
     * The shared counters a charge goes to: the account's and the domain's, where they have a limit.
     */
    private static List<SharedLimitStore.Charge> sharedCharges(String normalized, Resource resource, long amount,
                                                               Policy policy) {
        String name = resource.name().toLowerCase(Locale.ROOT);
        List<SharedLimitStore.Charge> charges = new ArrayList<>();
        if (policy.account.maximum(resource) > 0) {
            charges.add(new SharedLimitStore.Charge("submission:account:" + normalized + ":" + name, amount,
                    policy.account.maximum(resource)));
        }
        String domainKey = domain(normalized);
        if (domainKey != null && policy.domain.maximum(resource) > 0) {
            charges.add(new SharedLimitStore.Charge("submission:domain:" + domainKey + ":" + name, amount,
                    policy.domain.maximum(resource)));
        }
        return charges;
    }

    /**
     * Gives back bytes reserved from the shared budget and not used.
     */
    private void refundShared(String principal, long amount, Policy policy) {
        SharedLimitStore store = shared.get();
        if (store == null) return;
        List<String> names = sharedCharges(normalize(principal), Resource.BYTES, amount, policy).stream()
                .map(SharedLimitStore.Charge::name).toList();
        try {
            if (!names.isEmpty()) store.refund(names, amount);
        } catch (DistributedRedis.Unavailable e) {
            log.debug("Unused shared submission bytes not given back, they expire with their window: {}",
                    e.getMessage());
        }
    }

    private synchronized boolean consumeLocally(String normalized, Resource resource, long amount, Policy policy) {
        long now = clock.getAsLong();
        Usage account = get("account:" + normalized, policy, now);
        String domainKey = domain(normalized);
        Usage realm = domainKey == null ? null : get("domain:" + domainKey, policy, now);
        if (!fits(account, resource, amount, policy.account)
                || (realm != null && !fits(realm, resource, amount, policy.domain))) return false;
        charge(account, resource, amount);
        if (realm != null) charge(realm, resource, amount);
        return true;
    }

    private static boolean fits(Usage usage, Resource resource, long amount, Budget budget) {
        long maximum = budget.maximum(resource);
        return maximum == 0 || amount <= maximum - usage.quantities[resource.ordinal()];
    }

    private static void charge(Usage usage, Resource resource, long amount) {
        int index = resource.ordinal();
        usage.quantities[index] = amount > Long.MAX_VALUE - usage.quantities[index]
                ? Long.MAX_VALUE : usage.quantities[index] + amount;
    }

    public static boolean allowAuthentication(Connection connection, boolean verified) throws IOException {
        if (connection.getSession().getUsername().isBlank()) return true;
        try {
            boolean allowed = verified
                    ? INSTANCE.admit(connection.getSession().getUsername(), connection.getSession().getUID())
                    : INSTANCE.canAuthenticate(connection.getSession().getUsername());
            if (allowed) return true;
            log.warn("Authenticated submission admission limit exceeded");
        } catch (IllegalArgumentException | IllegalStateException e) {
            log.error("Submission limit admission unavailable: {}", e.getMessage());
        }
        connection.write("454 4.7.0 Submission admission is temporarily limited");
        return false;
    }

    public static boolean authenticationFailed(Connection connection) throws IOException {
        try {
            if (!connection.getSession().getUsername().isBlank()) INSTANCE.recordFailure(connection.getSession().getUsername());
        } catch (IllegalArgumentException | IllegalStateException e) {
            log.error("Submission auth-failure tracking unavailable: {}", e.getMessage());
            connection.write("454 4.7.0 Authentication tracking is unavailable");
            return false;
        }
        connection.write(SmtpResponses.AUTH_FAILED_535);
        return false;
    }

    public static boolean check(Connection connection, Resource resource, long amount) throws IOException {
        if (!connection.getSession().isAuth()) return true;
        try {
            if (INSTANCE.consume(connection.getSession().getUsername(), resource, amount)) return true;
            log.warn("Submission quota exceeded: resource={}", resource);
        } catch (IllegalArgumentException | IllegalStateException e) {
            log.error("Submission quota unavailable: {}", e.getMessage());
        }
        connection.write(resource == Resource.RECIPIENTS ? "452 4.7.0 Submission recipient limit exceeded"
                : "451 4.7.0 Submission limit exceeded");
        return false;
    }

    public static OutputStream receivingStream(Connection connection, OutputStream delegate) throws IOException {
        Policy policy;
        try {
            policy = Policy.read();
        } catch (IllegalArgumentException e) {
            throw new QuotaException("Invalid submission byte quota configuration", e);
        }
        if (!policy.enabled || !connection.getSession().isAuth()) return delegate;
        // A shared budget is reserved in blocks, so most writes need no Redis call, and what a
        // message did not use is given back when its stream closes. A block that does not fit is
        // retried at its size. While the store cannot be reached, each write is charged locally.
        int block = INSTANCE.shared.get() != null ? SHARED_BYTE_BLOCK : 0;
        return new FilterOutputStream(delegate) {
            private long reserved;
            private boolean reservedShared;
            private String reservedBy;

            private void reserve(int count) throws IOException {
                if (connection.getSession().isAuth()) {
                    if (count <= reserved) {
                        reserved -= count;
                        return;
                    }
                    long needed = count - reserved;
                    try {
                        String principal = connection.getSession().getUsername();
                        Charged charged = block > needed
                                ? INSTANCE.chargeBudget(principal, Resource.BYTES, block, needed, policy)
                                : Charged.REFUSED;
                        if (charged == Charged.SHARED) {
                            reserved = block - needed;
                            reservedShared = true;
                            reservedBy = principal;
                        } else if (charged == Charged.LOCAL) {
                            reserved = 0;
                        } else if (INSTANCE.consume(principal, Resource.BYTES, needed, policy)) {
                            reserved = 0;
                        } else {
                            throw new QuotaException("Authenticated submission byte limit exceeded");
                        }
                    } catch (IllegalArgumentException | IllegalStateException e) {
                        throw new QuotaException("Submission byte quota unavailable", e);
                    }
                }
            }
            @Override public void write(int value) throws IOException { reserve(1); out.write(value); }
            @Override public void write(byte[] bytes, int offset, int length) throws IOException {
                java.util.Objects.checkFromIndexSize(offset, length, bytes.length);
                reserve(length);
                out.write(bytes, offset, length);
            }
            @Override public void close() throws IOException {
                try {
                    super.close();
                } finally {
                    if (reservedShared && reserved > 0) {
                        long unused = reserved;
                        reserved = 0;
                        INSTANCE.refundShared(reservedBy, unused, policy);
                    }
                }
            }
        };
    }

    public static void releaseConnection(Connection connection) {
        INSTANCE.release(connection.getSession().getUID());
    }
}
