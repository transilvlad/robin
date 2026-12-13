package com.mimecast.robin.config.server;

import com.mimecast.robin.config.BasicConfig;

/**
 * Retry scheduler configuration.
 *
 * <p>This class provides type-safe access to retry backoff configuration settings
 * used by the {@link com.mimecast.robin.queue.RetryScheduler} for determining
 * wait times between message relay attempts.
 *
 * @see com.mimecast.robin.queue.RetryScheduler
 */
public class RetryConfig extends BasicConfig {

    /**
     * Default total number of retries.
     * <p>More than the default age allows even at the shortest jittered waits, so mail is given up
     * when it is five days old, as RFC 5321 advises, not when a count runs out first.
     */
    public static final int DEFAULT_TOTAL_RETRIES = 168;

    /**
     * Default initial wait time in minutes.
     */
    public static final int DEFAULT_FIRST_WAIT_MINUTES = 5;

    /**
     * Default growth factor for geometric progression.
     */
    public static final double DEFAULT_GROWTH_FACTOR = 2.0;

    /**
     * Default longest wait between retries in seconds.
     */
    public static final long DEFAULT_MAX_WAIT_SECONDS = 3600L;

    /**
     * Default jitter fraction applied to each wait.
     */
    public static final double DEFAULT_JITTER_FRACTION = 0.2;

    /**
     * Default age in seconds after which mail is given up: five days.
     */
    public static final long DEFAULT_MAX_AGE_SECONDS = 432000L;

    /**
     * Constructs a new RetryConfig instance with given map.
     *
     * @param map Configuration map.
     */
    public RetryConfig(java.util.Map map) {
        super(map);
        if (getFirstWaitMinutes() <= 0 || !Double.isFinite(getGrowthFactor()) || getGrowthFactor() < 1
                || getMaxWaitSeconds() <= 0 || !Double.isFinite(getJitterFraction())
                || getJitterFraction() < 0 || getJitterFraction() >= 1
                || getTotalRetries() < 0 || getMaxAgeSeconds() < 0) {
            throw new IllegalArgumentException("Invalid queue retry configuration");
        }
    }

    /**
     * Gets the total number of retries before giving up.
     *
     * @return Total retries.
     */
    public int getTotalRetries() {
        return Math.toIntExact(getLongProperty("totalRetries", (long) DEFAULT_TOTAL_RETRIES));
    }

    /**
     * Gets the initial wait time in minutes for the first retry.
     *
     * @return First wait time in minutes.
     */
    public int getFirstWaitMinutes() {
        return Math.toIntExact(getLongProperty("firstWaitMinutes", (long) DEFAULT_FIRST_WAIT_MINUTES));
    }

    /**
     * Gets the growth factor for geometric progression backoff.
     *
     * <p>Each retry wait time is calculated as:
     * {@code wait_seconds = firstWaitMinutes * 60 * (growthFactor ^ (retryCount - 1))}
     *
     * @return Growth factor.
     */
    public double getGrowthFactor() {
        return getDoubleProperty("growthFactor", DEFAULT_GROWTH_FACTOR);
    }

    public int getMaxWaitSeconds() {
        return Math.toIntExact(getLongProperty("maxWaitSeconds", DEFAULT_MAX_WAIT_SECONDS));
    }

    public double getJitterFraction() {
        return getDoubleProperty("jitterFraction", DEFAULT_JITTER_FRACTION);
    }

    /**
     * Gets the age after which mail is given up, from when it was queued.
     *
     * @return Maximum age in seconds; zero leaves only the retry count to give mail up.
     */
    public long getMaxAgeSeconds() {
        return getLongProperty("maxAgeSeconds", DEFAULT_MAX_AGE_SECONDS);
    }
}
