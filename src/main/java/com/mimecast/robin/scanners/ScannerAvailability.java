package com.mimecast.robin.scanners;

import com.google.gson.JsonObject;
import com.mimecast.robin.config.server.ScannerConfig.Stage;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Scanner transport that stops waiting on a stage that has stopped answering.
 *
 * <p>A stage that gives two scans in a row no answer within its {@code timeoutSeconds}, and answered
 * no other scan in that time, is unavailable: its scans fail at once for {@code retrySeconds}, so a
 * scanner that hangs costs a message nothing rather than the whole timeout. Then a single scan tries
 * it again, and the others keep failing at once until the stage answers one. Any HTTP response is an
 * answer, also one other than 200.
 *
 * <p>A single scan that times out changes nothing: the scanner may be slow with one message, not
 * hung, and messages of a stage that continues on failure would go unscanned while it is unavailable.
 * Neither does a scan that times out while the stage answers others, nor one that fails without
 * waiting, such as one whose connection is refused.
 *
 * <p>An outage is logged when it starts and when it ends, not on every scan. A stage with
 * {@code retrySeconds} 0 is asked every time.
 */
public final class ScannerAvailability implements ExternalScannerClient.Transport {
    private static final Logger log = LogManager.getLogger(ScannerAvailability.class);

    /**
     * Thrown for a scan that was not sent because its stage is unavailable.
     */
    public static final class Unavailable extends IOException {
        Unavailable(Stage stage) {
            super(stage + " is not answering");
        }
    }

    /**
     * Scans in a row a stage must leave without an answer to be unavailable.
     */
    private static final int TIMEOUTS_TO_UNAVAILABLE = 2;

    private static final class State {
        private boolean unavailable;
        private int timeouts;
        private boolean probing;
        private long retryAt;
        private long answers;
    }

    private final ExternalScannerClient.Transport transport;
    private final LongSupplier clock;
    private final Map<String, State> states = new ConcurrentHashMap<>();

    /**
     * Constructs a new ScannerAvailability over a transport.
     *
     * @param transport Scanner transport.
     */
    public ScannerAvailability(ExternalScannerClient.Transport transport) {
        this(transport, System::nanoTime);
    }

    ScannerAvailability(ExternalScannerClient.Transport transport, LongSupplier clock) {
        this.transport = transport;
        this.clock = clock;
    }

    @Override
    public JsonObject scan(Stage stage, ScanRequest request) throws IOException {
        if (stage.retrySeconds() == 0) {
            return transport.scan(stage, request);
        }
        State state = states.computeIfAbsent(stage.id(), ignored -> new State());
        boolean probe;
        long answers;
        synchronized (state) {
            probe = state.unavailable;
            if (probe) {
                if (state.probing || clock.getAsLong() - state.retryAt < 0) {
                    throw new Unavailable(stage);
                }
                state.probing = true;
            }
            answers = state.answers;
        }
        try {
            JsonObject response = transport.scan(stage, request);
            answered(stage, state);
            return response;
        } catch (ExternalScannerClient.HttpStatusException e) {
            answered(stage, state);
            throw e;
        } catch (InterruptedIOException e) {
            timedOut(stage, state, answers);
            throw e;
        } finally {
            if (probe) {
                synchronized (state) {
                    state.probing = false;
                }
            }
        }
    }

    private static void answered(Stage stage, State state) {
        synchronized (state) {
            state.answers++;
            state.timeouts = 0;
            if (state.unavailable) {
                state.unavailable = false;
                log.info("External scanner {} answers again; messages wait for its scans", stage.id());
            }
        }
    }

    /**
     * @param answers The stage's answers when the scan began.
     */
    private void timedOut(Stage stage, State state, long answers) {
        synchronized (state) {
            if (state.answers != answers
                    || ++state.timeouts < TIMEOUTS_TO_UNAVAILABLE && !state.unavailable) {
                return;
            }
            state.retryAt = clock.getAsLong() + TimeUnit.SECONDS.toNanos(stage.retrySeconds());
            if (!state.unavailable) {
                state.unavailable = true;
                log.warn("External scanner {} gave {} scans in a row no answer within {} seconds; its scans fail at "
                                + "once, with one trying it every {} seconds", stage.id(), state.timeouts,
                        stage.timeoutSeconds(), stage.retrySeconds());
            }
        }
    }
}
