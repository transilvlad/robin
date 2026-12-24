package com.mimecast.robin.smtp.security;

import com.mimecast.robin.config.server.AdaptiveRateConfig;
import com.mimecast.robin.config.server.ListenerConfig;
import com.mimecast.robin.smtp.metrics.SmtpMetrics;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.HashMap;
import java.util.Map;

/**
 * Applies adaptive rate limiting by reducing connection limits under high server load.
 * <p>When the ratio of active connections to the configured maximum exceeds the high-load
 * threshold, this class returns a modified {@link ListenerConfig} with per-IP connection
 * and rate-window limits multiplied by the configured reduction factor.
 * <p>This class is stateless and thread-safe.
 */
public class AdaptiveRateLimiter {
    private static final Logger log = LogManager.getLogger(AdaptiveRateLimiter.class);

    /**
     * Returns an effective {@link ListenerConfig} with limits adjusted for current server load.
     * <p>If adaptive rate limiting is disabled, or if the current load is below the high-load
     * threshold, the original {@code base} config is returned unchanged.
     *
     * @param base     The base listener configuration.
     * @param adaptive The adaptive rate configuration.
     * @return The effective listener config to use for connection limit checks.
     */
    public static ListenerConfig applyAdaptiveLimits(ListenerConfig base, AdaptiveRateConfig adaptive) {
        if (!adaptive.isEnabled()) {
            return base;
        }

        int maxTotal = base.getMaxTotalConnections();
        if (maxTotal <= 0) {
            return base;
        }

        // The node's own load: maxTotalConnections is each node's limit, also when counts are shared.
        int active = ConnectionTracker.getNodeActiveConnections();
        double load = active / (double) maxTotal;

        if (load >= adaptive.getHighThreshold()) {
            double factor = adaptive.getReductionFactor();
            log.info("High server load detected ({} active / {} max): reducing connection limits by factor {}",
                    active, maxTotal, factor);
            SmtpMetrics.incrementAdaptiveRateLimitApplied();
            return buildReducedConfig(base, factor);
        }

        return base;
    }

    /**
     * Builds a new {@link ListenerConfig} with per-IP and per-window limits multiplied by the given factor.
     *
     * @param base   The original listener configuration.
     * @param factor The reduction factor to apply (e.g., 0.5 to halve the limits).
     * @return A new ListenerConfig with reduced limits.
     */
    private static ListenerConfig buildReducedConfig(ListenerConfig base, double factor) {
        Map<String, Object> newMap = new HashMap<>(base.getMap());

        int reducedPerIp = reduce(base.getMaxConnectionsPerIp(), factor);
        int reducedPerWindow = reduce(base.getMaxConnectionsPerWindow(), factor);
        int reducedCommandsPerMin = reduce(base.getMaxCommandsPerMinute(), factor);

        newMap.put("maxConnectionsPerIp", (long) reducedPerIp);
        newMap.put("maxConnectionsPerWindow", (long) reducedPerWindow);
        newMap.put("maxCommandsPerMinute", (long) reducedCommandsPerMin);

        log.debug("Adaptive limits: maxConnectionsPerIp={}, maxConnectionsPerWindow={}, maxCommandsPerMinute={}",
                reducedPerIp, reducedPerWindow, reducedCommandsPerMin);

        return new ListenerConfig(newMap);
    }

    /**
     * Reduces a limit by the given factor, to no less than 1. A limit that is off stays off.
     *
     * @param limit  The limit, 0 for none.
     * @param factor The reduction factor to apply (e.g., 0.5 to halve the limit).
     * @return The reduced limit.
     */
    public static int reduce(int limit, double factor) {
        return limit > 0 ? Math.max(1, (int) (limit * factor)) : limit;
    }
}
