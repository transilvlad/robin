package com.mimecast.robin.config.server;

import com.mimecast.robin.config.ConfigFoundation;
import com.mimecast.robin.smtp.security.WhitelistMatcher;
import org.apache.commons.lang3.StringUtils;

import java.util.List;
import java.util.Map;

/**
 * Listener configuration for SMTP ports.
 *
 * <p>This class provides type safe access to listener-specific configuration.
 * <p>Each SMTP port (smtp, secure, submission) can have its own configuration.
 */
public class ListenerConfig extends ConfigFoundation {

    /**
     * Constructs a new ListenerConfig instance.
     */
    public ListenerConfig() {
        super();
    }

    /**
     * Constructs a new ListenerConfig instance with configuration map.
     *
     * @param map Configuration map.
     */
    public ListenerConfig(Map<String, Object> map) {
        super();
        this.map = map;
    }

    /**
     * Gets backlog size.
     *
     * @return Backlog size.
     */
    public int getBacklog() {
        return Math.toIntExact(getLongProperty("backlog", 25L));
    }

    /**
     * Gets the load balancers whose PROXY protocol header gives the client's address.
     * <p>Connections from these addresses and CIDR blocks must start with a PROXY protocol
     * header, version 1 or 2; connections from anywhere else are served as they come.
     * <p>Entries are IP addresses and CIDR blocks, never host names, so matching a connection
     * never waits on DNS.
     *
     * @return Trusted addresses and CIDR blocks; empty when the header is not used (default).
     * @throws IllegalArgumentException If an entry is not an IP address or CIDR block.
     */
    public List<WhitelistMatcher.Block> getProxyProtocolTrusted() {
        try {
            return WhitelistMatcher.Block.parseAll(getListProperty("proxyProtocolTrusted", List.of()));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("proxyProtocolTrusted: " + e.getMessage(), e);
        }
    }

    /**
     * Gets minimum pool size.
     *
     * @return Thread pool min size.
     */
    public int getMinimumPoolSize() {
        return Math.toIntExact(getLongProperty("minimumPoolSize", 1L));
    }

    /**
     * Gets maximum pool size.
     * <p>Each SMTP session holds one worker thread. The default matches the default
     * {@link #getMaxTotalConnections()} and is well above {@link #getMaxConnectionsPerIp()},
     * so a few client IPs cannot occupy every worker.
     *
     * @return Thread pool max size (default: 100).
     */
    public int getMaximumPoolSize() {
        return Math.toIntExact(getLongProperty("maximumPoolSize", 100L));
    }

    /**
     * Gets thread keep alive time.
     *
     * @return Time in seconds.
     */
    public int getThreadKeepAliveTime() {
        return Math.toIntExact(getLongProperty("threadKeepAliveTime", 60L));
    }

    /**
     * Gets transactions limit.
     * <p>This defines how many commands will be processed before breaking receipt loop.
     *
     * @return Transactions limit.
     */
    public int getTransactionsLimit() {
        return Math.toIntExact(getLongProperty("transactionsLimit", 305L));
    }

    /**
     * Gets recipients limit.
     * <p>This defines how many recipients will be processed before rejecting them.
     *
     * @return Recipients limit.
     */
    public int getRecipientsLimit() {
        return Math.toIntExact(getLongProperty("recipientsLimit", 100L));
    }

    /**
     * Gets envelope limit.
     * <p>This defines how many envelopes will be processed before breaking receipt loop.
     *
     * @return Envelope limit.
     */
    public int getEnvelopeLimit() {
        return Math.toIntExact(getLongProperty("envelopeLimit", 100L));
    }

    /**
     * Gets Received headers limit.
     * <p>This defines how many servers a message may have gone through before it is refused as looping (RFC 5321 6.3).
     *
     * @return Received headers limit, or 0 for none.
     */
    public int getReceivedHeadersLimit() {
        return Math.toIntExact(getLongProperty("receivedHeadersLimit", 100L));
    }

    /**
     * Gets skip MAIL FROM validation flag.
     * <p>When true, skip {@code InternetAddress.validate()} for the MAIL FROM address.
     * Command syntax and {@code InternetAddress} parsing are still enforced.
     * An explicit null reverse-path ({@code MAIL FROM:<>}) is accepted in either mode.
     *
     * <p>A nonblank {@code mta.skipfromvalidation} JVM system property overrides all
     * listeners' {@code skipFromValidation} JSON5 values. An absent or blank property
     * leaves the listener value unchanged (default {@code false}). External applications
     * may set this property; Robin does not synchronize ApplicationSettings itself.
     *
     * @return Boolean.
     */
    public boolean isSkipFromValidation() {
        String override = System.getProperty("mta.skipfromvalidation");
        if (StringUtils.isNotBlank(override)) {
            return Boolean.parseBoolean(override);
        }
        return getBooleanProperty("skipFromValidation", false);
    }

    /**
     * Gets email size limit.
     * <p>This defines how big emails will be accepted.
     *
     * @return Email size limit.
     */
    public int getEmailSizeLimit() {
        return Math.toIntExact(getLongProperty("messageSizeLimit",
                getLongProperty("emailSizeLimit", 10242400L)));
    }

    public boolean isAuthenticationRequired() {
        return getBooleanProperty("requireAuthentication", false);
    }

    /**
     * Gets error limit.
     * <p>This defines how many syntax errors should be permitted before interrupting the receipt.
     *
     * @return Error limit.
     */
    public int getErrorLimit() {
        return Math.toIntExact(getLongProperty("errorLimit", 3L));
    }

    /**
     * Gets maximum concurrent connections per IP address.
     * <p>This limits how many simultaneous connections a single IP can establish.
     *
     * @return Maximum connections per IP (default: 10, 0 to disable).
     */
    public int getMaxConnectionsPerIp() {
        return Math.toIntExact(getLongProperty("maxConnectionsPerIp", 10L));
    }

    /**
     * Gets maximum total concurrent connections.
     * <p>This limits the total number of simultaneous connections to the listener.
     *
     * @return Maximum total connections (default: 100, 0 to disable).
     */
    public int getMaxTotalConnections() {
        return Math.toIntExact(getLongProperty("maxTotalConnections", 100L));
    }

    /**
     * Gets connection rate limit time window in seconds.
     * <p>This defines the time window for measuring connection rate.
     *
     * @return Rate limit window in seconds (default: 60).
     */
    public int getRateLimitWindowSeconds() {
        return Math.toIntExact(getLongProperty("rateLimitWindowSeconds", 60L));
    }

    /**
     * Gets maximum new connections per IP within rate limit window.
     * <p>This limits how many new connections an IP can establish within the time window.
     *
     * @return Maximum connections per window (default: 30, 0 to disable).
     */
    public int getMaxConnectionsPerWindow() {
        return Math.toIntExact(getLongProperty("maxConnectionsPerWindow", 30L));
    }

    /**
     * Gets maximum commands per minute per connection.
     * <p>This limits command rate to prevent command flooding attacks.
     *
     * @return Maximum commands per minute (default: 100, 0 to disable).
     */
    public int getMaxCommandsPerMinute() {
        return Math.toIntExact(getLongProperty("maxCommandsPerMinute", 100L));
    }

    /**
     * Gets minimum data transfer rate in bytes per second.
     * <p>This prevents slowloris attacks during DATA/BDAT commands.
     *
     * @return Minimum bytes per second (default: 10240, 0 to disable).
     */
    public int getMinDataRateBytesPerSecond() {
        return Math.toIntExact(getLongProperty("minDataRateBytesPerSecond", 10240L));
    }

    /**
     * Gets maximum data transfer timeout in seconds.
     * <p>This sets an absolute maximum time for DATA/BDAT commands.
     *
     * @return Maximum data timeout in seconds (default: 300).
     */
    public int getMaxDataTimeoutSeconds() {
        return Math.toIntExact(getLongProperty("maxDataTimeoutSeconds", 300L));
    }

    /**
     * Gets command timeout in seconds.
     * <p>This bounds the time to receive one command line, however slowly it trickles in.
     *
     * @return Command timeout in seconds (default: 300, 0 to disable).
     */
    public int getCommandTimeoutSeconds() {
        return Math.toIntExact(getLongProperty("commandTimeoutSeconds", 300L));
    }

    /**
     * Gets session timeout in seconds.
     * <p>No command is read once a connection is this old.
     *
     * @return Session timeout in seconds (default: 1800, 0 to disable).
     */
    public int getSessionTimeoutSeconds() {
        return Math.toIntExact(getLongProperty("sessionTimeoutSeconds", 1800L));
    }

    /**
     * Gets command timeout in seconds while this listener is under stress.
     * <p>This bounds the time to receive one command line, or one DATA line, while this node's
     * connections are at or above {@link #getStressThresholdPercent()} of {@link #getMaxTotalConnections()},
     * or this listener's busy workers are at or above that share of {@link #getMaximumPoolSize()}.
     *
     * @return Stress command timeout in seconds (default: 10, 0 to disable).
     */
    public int getStressCommandTimeoutSeconds() {
        return Math.toIntExact(getLongProperty("stressCommandTimeoutSeconds", 10L));
    }

    /**
     * Gets the share of {@link #getMaxTotalConnections()} or of {@link #getMaximumPoolSize()} at which
     * this listener is under stress.
     *
     * @return Stress threshold in percent (default: 80, 0 to disable).
     */
    public int getStressThresholdPercent() {
        return Math.toIntExact(getLongProperty("stressThresholdPercent", 80L));
    }

    /**
     * Gets how many connections on this node put it under stress, when DoS protection is enabled.
     * <p>That is {@link #getStressThresholdPercent()} of {@link #getMaxTotalConnections()}, rounded up.
     *
     * @return Connections at or above which this node is under stress, 0 when stress timeouts are off.
     */
    public int getStressConnections() {
        return stressShare(getMaxTotalConnections());
    }

    /**
     * Gets how many busy workers of this listener put it under stress, when DoS protection is enabled.
     * <p>That is {@link #getStressThresholdPercent()} of {@link #getMaximumPoolSize()}, rounded up.
     *
     * @return Busy workers at or above which this listener is under stress, 0 when stress timeouts are off.
     */
    public int getStressWorkers() {
        return stressShare(getMaximumPoolSize());
    }

    /**
     * Gets the stress threshold share of a limit, rounded up and at least 1.
     *
     * @param limit Limit, 0 for none.
     * @return Share of the limit, 0 when stress timeouts are off or there is no limit.
     */
    private int stressShare(long limit) {
        long percent = getStressThresholdPercent();
        if (!isDosProtectionEnabled() || getStressCommandTimeoutSeconds() <= 0 || limit <= 0 || percent <= 0) {
            return 0;
        }
        return (int) Math.max(1, (limit * percent + 99) / 100);
    }

    /**
     * Gets the delay in milliseconds before serving each command over {@link #getMaxCommandsPerMinute()}.
     * <p>A connection sending flat out is slowed to about the limit rather than cut off. With no delay, or
     * while the listener is under stress, a connection over the limit is closed instead.
     *
     * @return Tarpit delay in milliseconds (default: 1000, 0 to close connections over the limit).
     */
    public int getTarpitDelayMillis() {
        return Math.toIntExact(getLongProperty("tarpitDelayMillis", 1000L));
    }

    /**
     * Gets whether to enable DoS protections.
     * <p>When disabled, all rate limiting and connection controls are bypassed.
     *
     * @return True if DoS protections enabled (default: true).
     */
    public boolean isDosProtectionEnabled() {
        return getBooleanProperty("dosProtectionEnabled", true);
    }

    /**
     * Gets a read deadline the given number of seconds from now, when DoS protection is enabled.
     *
     * @param seconds Timeout in seconds, 0 for none.
     * @return Deadline in epoch milliseconds, 0 for none.
     */
    public long getReadDeadline(int seconds) {
        return isDosProtectionEnabled() && seconds > 0 ? System.currentTimeMillis() + seconds * 1000L : 0;
    }

    // Setter methods for DoS protection configuration

    public ListenerConfig setDosProtectionEnabled(boolean enabled) {
        map.put("dosProtectionEnabled", enabled);
        return this;
    }

    public ListenerConfig setMaxConnectionsPerIp(int max) {
        map.put("maxConnectionsPerIp", (long) max);
        return this;
    }

    public ListenerConfig setMaxTotalConnections(int max) {
        map.put("maxTotalConnections", (long) max);
        return this;
    }

    public ListenerConfig setRateLimitWindowSeconds(int seconds) {
        map.put("rateLimitWindowSeconds", (long) seconds);
        return this;
    }

    public ListenerConfig setMaxConnectionsPerWindow(int max) {
        map.put("maxConnectionsPerWindow", (long) max);
        return this;
    }

    public ListenerConfig setMaxCommandsPerMinute(int max) {
        map.put("maxCommandsPerMinute", (long) max);
        return this;
    }

    public ListenerConfig setMinDataRateBytesPerSecond(int bytesPerSecond) {
        map.put("minDataRateBytesPerSecond", (long) bytesPerSecond);
        return this;
    }

    public ListenerConfig setMaxDataTimeoutSeconds(int seconds) {
        map.put("maxDataTimeoutSeconds", (long) seconds);
        return this;
    }

    public ListenerConfig setCommandTimeoutSeconds(int seconds) {
        map.put("commandTimeoutSeconds", (long) seconds);
        return this;
    }

    public ListenerConfig setSessionTimeoutSeconds(int seconds) {
        map.put("sessionTimeoutSeconds", (long) seconds);
        return this;
    }

    public ListenerConfig setStressCommandTimeoutSeconds(int seconds) {
        map.put("stressCommandTimeoutSeconds", (long) seconds);
        return this;
    }

    public ListenerConfig setStressThresholdPercent(int percent) {
        map.put("stressThresholdPercent", (long) percent);
        return this;
    }

    public ListenerConfig setTarpitDelayMillis(int millis) {
        map.put("tarpitDelayMillis", (long) millis);
        return this;
    }
}
