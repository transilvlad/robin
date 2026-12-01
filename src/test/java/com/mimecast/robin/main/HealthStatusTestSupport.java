package com.mimecast.robin.main;

/**
 * Lets tests in other packages drive the server lifecycle flags behind {@link HealthStatus}.
 */
public final class HealthStatusTestSupport {
    private HealthStatusTestSupport() {
    }

    public static void markStarted() {
        HealthStatus.markStarted();
    }

    public static void markStopping() {
        HealthStatus.markStopping();
    }

    public static void reset() {
        HealthStatus.reset();
    }
}
