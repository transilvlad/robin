package com.mimecast.robin.main;

import com.mimecast.robin.smtp.SmtpListener;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.List;

/**
 * Server health shared by every {@code /health} endpoint.
 *
 * <p>The server is {@link State#UP} only once startup has finished and every configured SMTP listener is accepting
 * connections, so a port that failed to bind makes the server report {@link State#DOWN}.
 */
public final class HealthStatus {

    /**
     * Server health state.
     */
    public enum State {
        /** Startup has not finished or a listener has not bound yet. */
        STARTING,
        /** Startup finished and every SMTP listener is accepting connections. */
        UP,
        /** A listener failed to bind or stopped accepting connections. */
        DOWN,
        /** The server is shutting down. */
        STOPPING
    }

    private static final long START_MILLIS = ManagementFactory.getRuntimeMXBean().getStartTime();

    private static volatile boolean started = false;
    private static volatile boolean stopping = false;

    private HealthStatus() {
    }

    /**
     * Records that server startup has finished and listeners were submitted.
     */
    static void markStarted() {
        started = true;
    }

    /**
     * Records that the server has begun shutting down.
     */
    static void markStopping() {
        stopping = true;
    }

    /**
     * Clears the lifecycle flags.
     */
    static void reset() {
        started = false;
        stopping = false;
    }

    /**
     * Gets the current server state.
     *
     * @return State.
     */
    public static State current() {
        return evaluate(started, stopping, Server.getListeners());
    }

    /**
     * Derives a state from lifecycle flags and listeners.
     *
     * @param started   Whether startup has finished.
     * @param stopping  Whether shutdown has begun.
     * @param listeners Configured SMTP listeners.
     * @return State.
     */
    static State evaluate(boolean started, boolean stopping, List<SmtpListener> listeners) {
        if (stopping) {
            return State.STOPPING;
        }
        if (!started) {
            return State.STARTING;
        }
        State state = State.UP;
        for (SmtpListener listener : listeners) {
            if (listener.isPending()) {
                state = State.STARTING;
            } else if (!listener.isListening()) {
                return State.DOWN;
            }
        }
        return state;
    }

    /**
     * Gets the HTTP status code for a state.
     *
     * @param state State.
     * @return 200 when up, otherwise 503.
     */
    public static int httpCode(State state) {
        return state == State.UP ? 200 : 503;
    }

    /**
     * Gets the time since the JVM started, formatted for health responses.
     *
     * @return Uptime such as {@code 0d 1h 2m 3s}.
     */
    public static String uptime() {
        Duration uptime = Duration.ofMillis(System.currentTimeMillis() - START_MILLIS);
        return String.format("%dd %dh %dm %ds",
                uptime.toDays(), uptime.toHoursPart(), uptime.toMinutesPart(), uptime.toSecondsPart());
    }

    /**
     * Gets the public health body, which is safe to serve without authentication.
     *
     * @param state State.
     * @return JSON with only {@code status} and {@code uptime}.
     */
    public static String json(State state) {
        return String.format("{\"status\":\"%s\",\"uptime\":\"%s\"}", state, uptime());
    }
}
