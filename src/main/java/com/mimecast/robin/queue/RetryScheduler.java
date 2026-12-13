package com.mimecast.robin.queue;

import com.mimecast.robin.config.server.RetryConfig;
import com.mimecast.robin.main.Config;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Retry scheduler utility class.
 * <p>Schedules retries using a geometric progression backoff strategy.
 * <p>The general idea is to space out retries to avoid overwhelming the system or remote servers.
 * This is particularly useful for email delivery where transient issues may resolve over time.
 * <p>The wait time before each retry is calculated using the formula:
 * <pre>
 *     wait_seconds = firstWaitMinutes * 60 * (growthFactor ^ (retry_count - 1))
 * </pre>
 * <p>Configuration is read from the queue configuration file (queue.json5) under the "retry" key.
 * The defaults give mail up when it is five days old, as RFC 5321 section 4.5.4.1 advises, retrying
 * soon at first, for short outages and greylisting, then hourly:
 * <ul>
 *     <li>Total retries: 168, more than five days of hourly retries</li>
 *     <li>Initial wait time: 5 minutes</li>
 *     <li>Growth factor: 2.0</li>
 *     <li>Longest wait: 1 hour</li>
 *     <li>Jitter: 20%, so retries after an outage are spread out</li>
 *     <li>Maximum age: 5 days</li>
 * </ul>
 * <p>Characteristics:
 * <ul>
 *     <li>Wait times increase geometrically</li>
 *     <li>Waits are bounded by maxWaitSeconds, including configured jitter.</li>
 *     <li>Queue age is independently bounded when maxAgeSeconds is enabled.</li>
 *     <li>After reaching the maximum number of retries, the method returns -1 to indicate no further retries.</li>
 * </ul>
 * <p>Wait times before jitter with the default configuration: 5, 10, 20 and 40 minutes, then 1 hour
 * for every later retry.
 * <p>Example usage:
 * <pre>
 *     int waitTime = RetryScheduler.getNextRetry(currentRetryCount);
 * </pre>
 *
 * @see RetryConfig
 */
public class RetryScheduler {

    /**
     * Private constructor to prevent instantiation.
     */
    private RetryScheduler() {
        throw new IllegalStateException("Utility class");
    }

    /**
     * Get the next retry wait time in seconds.
     *
     * @param retryCount Current retry count.
     * @return Wait time in seconds or -1 if no more retries.
     */
    public static int getNextRetry(int retryCount) {
        return getNextRetry(getRetryConfig(), retryCount);
    }

    /**
     * Get the next retry wait time in seconds for a caller-supplied retry configuration.
     * <p>Used by retry consumers other than the relay queue, such as bot endpoint delivery.
     *
     * @param config     Retry configuration.
     * @param retryCount Current retry count.
     * @return Wait time in seconds or -1 if no more retries.
     */
    public static int getNextRetry(RetryConfig config, int retryCount) {
        return calculateDelay(config, retryCount, ThreadLocalRandom.current().nextDouble());
    }

    static int calculateDelay(RetryConfig config, int retryCount, double random) {
        double growth = config.getGrowthFactor();
        double jitter = config.getJitterFraction();
        if (random < 0 || random > 1 || !Double.isFinite(random)) {
            throw new IllegalArgumentException("Invalid retry jitter sample");
        }
        if (retryCount > config.getTotalRetries()) {
            return -1;
        }
        double seconds = Math.min(config.getMaxWaitSeconds(),
                config.getFirstWaitMinutes() * 60.0 * Math.pow(growth, Math.max(0L, (long) retryCount - 1)));
        seconds *= 1.0 - jitter + 2.0 * jitter * random;
        return (int) Math.max(1L, Math.round(Math.min(config.getMaxWaitSeconds(), seconds)));
    }

    public static long getMaxAgeSeconds() {
        return getRetryConfig().getMaxAgeSeconds();
    }

    public static void validateConfiguration() {
        getRetryConfig();
    }

    /**
     * Gets the total number of retries from configuration.
     *
     * @return Total retries.
     */
    public static int getTotalRetries() {
        return getRetryConfig().getTotalRetries();
    }

    /**
     * Gets the initial wait time in minutes from configuration.
     *
     * @return First wait time in minutes.
     */
    public static int getFirstWaitMinutes() {
        return getRetryConfig().getFirstWaitMinutes();
    }

    /**
     * Gets the growth factor from configuration.
     *
     * @return Growth factor.
     */
    public static double getGrowthFactor() {
        return getRetryConfig().getGrowthFactor();
    }

    /**
     * Gets the retry configuration from server config.
     *
     * @return RetryConfig instance.
     */
    private static RetryConfig getRetryConfig() {
        var queueConfig = Config.getServer().getQueue();
        if (queueConfig.getMap().containsKey("retry")) {
            return new RetryConfig(queueConfig.getMapProperty("retry"));
        }
        // Return config with all defaults if "retry" section doesn't exist.
        return new RetryConfig(new java.util.HashMap<>());
    }
}
