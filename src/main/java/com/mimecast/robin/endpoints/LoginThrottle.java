package com.mimecast.robin.endpoints;

import com.google.common.net.InetAddresses;
import com.mimecast.robin.config.BasicConfig;
import com.mimecast.robin.config.server.EndpointConfig;
import com.mimecast.robin.smtp.security.FailureCounter;
import com.mimecast.robin.smtp.security.SharedLimitStore;
import com.mimecast.robin.util.InternalAddresses;
import com.mimecast.robin.util.LogThrottle;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Slows and refuses repeated failed logins on the API's authentication endpoints.
 * <p>Nothing keyed on the account alone ever refuses a login, so neither a device with an old password nor someone
 * who knows the address can lock its owner out:
 * <ul>
 *   <li>A client address with {@code perClient} failures in the window is refused, whatever accounts it tries, so
 *   one guess sprayed over many accounts is limited. A local address is not: webmail and a proxy in front of
 *   Robin's log every user in from one, and refusing it would lock them all out.</li>
 *   <li>An account and client address pair with {@code perAccountAndClient} failures is refused; the account stays
 *   open from other addresses.</li>
 *   <li>Each failure for an account after the first, from any address, delays its failed answers by
 *   {@code delayStepMillis} more, up to {@code maxDelayMillis}. A right password is answered at once.</li>
 * </ul>
 * <p>Failures are counted through a {@link FailureCounter}, so with a shared limit store every node sees them.
 */
final class LoginThrottle {
    private static final Logger log = LogManager.getLogger(LoginThrottle.class);
    private static final LogThrottle CAPACITY_LOG = new LogThrottle(Duration.ofMinutes(1));

    /**
     * Failures of clients and of accounts from one client, shared by every endpoint of this node.
     */
    private static final FailureCounter SHARED = new FailureCounter("login:failures:", System::nanoTime, 100_000,
            SharedLimitStore::get);

    /**
     * Failures of accounts from any address, counted apart: logins that give no client address count
     * only here, and must not take the room of what refuses a client.
     */
    private static final FailureCounter SHARED_ACCOUNTS = new FailureCounter("login:accounts:", System::nanoTime,
            100_000, SharedLimitStore::get);

    /**
     * Longest account name kept: no address is longer, and each name counted is kept for the window.
     */
    private static final int MAX_ACCOUNT_CHARS = 320;

    /**
     * Throttle settings, from the API endpoint's {@code loginFailures} section.
     *
     * @param enabled             Whether failures are counted.
     * @param windowSeconds       How long failures are remembered from the first.
     * @param perClient           Failures from one client address before it is refused, 0 for no limit.
     * @param perAccountAndClient Failures for one account from one address before that pair is refused, 0 for no limit.
     * @param delayStepMillis     Delay added to a failed answer for each recent failure of its account.
     * @param maxDelayMillis      Longest delay; kept under the time callers wait for an answer.
     */
    record Settings(boolean enabled, long windowSeconds, long perClient, long perAccountAndClient,
                    long delayStepMillis, long maxDelayMillis) {

        /**
         * Default settings.
         */
        static final Settings DEFAULT = new Settings(true, 900, 20, 10, 500, 5000);

        /**
         * Reads the settings of an endpoint.
         *
         * @param config Endpoint configuration.
         * @return Settings.
         */
        static Settings from(EndpointConfig config) {
            Object section = config.getMap().get("loginFailures");
            BasicConfig c = new BasicConfig(section instanceof Map<?, ?> map ? map : Map.of());
            return new Settings(c.getBooleanProperty("enabled", DEFAULT.enabled),
                    c.getLongProperty("windowSeconds", DEFAULT.windowSeconds, 1, 86400),
                    c.getLongProperty("perClient", DEFAULT.perClient, 0, 1_000_000),
                    c.getLongProperty("perAccountAndClient", DEFAULT.perAccountAndClient, 0, 1_000_000),
                    c.getLongProperty("delayStepMillis", DEFAULT.delayStepMillis, 0, 10_000),
                    c.getLongProperty("maxDelayMillis", DEFAULT.maxDelayMillis, 0, 9_000));
        }
    }

    private final Settings settings;
    private final FailureCounter failures;
    private final FailureCounter accounts;
    private final long windowNanos;

    /**
     * Constructs a throttle counting on this node's shared failure counter.
     *
     * @param settings Settings.
     */
    LoginThrottle(Settings settings) {
        this(settings, SHARED, SHARED_ACCOUNTS);
    }

    /**
     * Constructs a throttle counting on a given failure counter.
     *
     * @param settings Settings.
     * @param failures Failure counter.
     */
    LoginThrottle(Settings settings, FailureCounter failures, FailureCounter accounts) {
        this.settings = settings;
        this.failures = failures;
        this.accounts = accounts;
        this.windowNanos = TimeUnit.SECONDS.toNanos(settings.windowSeconds());
    }

    /**
     * Tells whether a client address is refused for failing too often.
     *
     * @param client Client address, or blank when unknown.
     * @return True if refused.
     */
    boolean clientRefused(String client) {
        return settings.enabled() && settings.perClient() > 0 && !blank(client) && !shared(client)
                && !failures.below("client:" + client, settings.perClient(), windowNanos);
    }

    /**
     * Tells whether an account is refused from a client address for failing too often there.
     *
     * @param account Account.
     * @param client  Client address, or blank when unknown.
     * @return True if refused.
     */
    boolean refused(String account, String client) {
        return clientRefused(client) || (settings.enabled() && settings.perAccountAndClient() > 0 && !blank(client)
                && !failures.below(pair(account, client), settings.perAccountAndClient(), windowNanos));
    }

    /**
     * Records a failed login.
     *
     * @param account Account.
     * @param client  Client address, or blank when unknown.
     */
    void failed(String account, String client) {
        if (!settings.enabled()) return;
        // What refuses a login first, and each on its own: one there is no room to count leaves the others counted.
        if (!blank(client)) {
            record(failures, "client:" + client);
            record(failures, pair(account, client));
        }
        record(accounts, normalize(account));
    }

    private void record(FailureCounter counter, String key) {
        try {
            counter.record(key, windowNanos);
        } catch (IllegalStateException e) {
            if (CAPACITY_LOG.due("capacity")) {
                log.warn("Login failures not counted: {}", e.getMessage());
            }
        }
    }

    /**
     * Gets the delay for a failed answer for an account: a step for each of its recent failures after the first,
     * from any address.
     *
     * @param account Account.
     * @return Delay in milliseconds.
     */
    long delayMillis(String account) {
        if (!settings.enabled() || settings.delayStepMillis() == 0) return 0;
        long repeated = Math.max(0, accounts.failures(normalize(account), windowNanos) - 1);
        return Math.min(settings.maxDelayMillis(), Math.min(repeated, settings.maxDelayMillis()) * settings.delayStepMillis());
    }

    /**
     * Gets the seconds a refused client is told to wait.
     *
     * @return Window length in seconds.
     */
    long retryAfterSeconds() {
        return settings.windowSeconds();
    }

    /**
     * Tells whether a client address is a local one, which many users share.
     */
    private static boolean shared(String client) {
        return InetAddresses.isInetAddress(client) && InternalAddresses.isLocal(InetAddresses.forString(client));
    }

    private static String pair(String account, String client) {
        return "pair:" + normalize(account) + "|" + client;
    }

    private static String normalize(String account) {
        String name = account == null ? "" : account.trim().toLowerCase(Locale.ROOT);
        return name.length() > MAX_ACCOUNT_CHARS ? name.substring(0, MAX_ACCOUNT_CHARS) : name;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
