package com.mimecast.robin.queue.relay;

import com.mimecast.robin.main.Config;
import com.mimecast.robin.mime.headers.ChaosHeaders;
import com.mimecast.robin.mime.headers.MimeHeader;
import com.mimecast.robin.queue.RelaySession;
import com.mimecast.robin.smtp.SmtpResponses;
import com.mimecast.robin.smtp.transaction.EnvelopeTransactionList;
import com.mimecast.robin.storage.LocalStorageClient;
import com.mimecast.robin.util.Sleep;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.Pair;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Dovecot LDA client.
 * <p>This provides the implementation for delivering emails using Dovecot LDA.
 * <p>It only supports single envelopes at a time given the way storage implementation works.
 *
 * @see LocalStorageClient
 */
public class DovecotLdaClient {
    private static final Logger log = LogManager.getLogger(DovecotLdaClient.class);

    /**
     * Semaphore to limit concurrent LDA subprocess spawning.
     * Initialized with maxConcurrency from configuration, defaults to 50.
     */
    private static volatile Semaphore ldaSemaphore;

    /**
     * Monitoring counters for LDA subprocess behavior.
     */
    private static final AtomicInteger activeLdaProcesses = new AtomicInteger(0);
    private static final AtomicInteger totalLdaAttempts = new AtomicInteger(0);
    private static final AtomicInteger totalLdaTimeouts = new AtomicInteger(0);
    private static final AtomicInteger totalLdaConcurrencyFailures = new AtomicInteger(0);

    /**
     * Most of an LDA process's output kept, from each of its standard and error output.
     */
    static final int MAX_OUTPUT_BYTES = 64 * 1024;

    /**
     * Longest wait for an exited LDA process's output, and its input to be closed.
     */
    private static final long OUTPUT_WAIT_SECONDS = 1;

    private final RelaySession relaySession;
    
    /**
     * Chaos headers for testing exceptions.
     */
    private ChaosHeaders chaosHeaders;

    /**
     * Constructs new DovecotLdaClient instance.
     *
     * @param relaySession RelaySession instance.
     */
    public DovecotLdaClient(RelaySession relaySession) {
        this.relaySession = relaySession;
    }

    /**
     * Sets chaos headers for testing.
     *
     * @param chaosHeaders ChaosHeaders instance.
     * @return Self.
     */
    public DovecotLdaClient setChaosHeaders(ChaosHeaders chaosHeaders) {
        this.chaosHeaders = chaosHeaders;
        return this;
    }

    /**
     * Initializes the LDA semaphore with maxConcurrency from configuration.
     * Uses double-checked locking for thread-safe lazy initialization.
     */
    private static void initializeSemaphore() {
        if (ldaSemaphore == null) {
            synchronized (DovecotLdaClient.class) {
                if (ldaSemaphore == null) {
                    int maxConcurrency = Config.getServer().getDovecot().getSaveLda().getMaxConcurrency();
                    ldaSemaphore = new Semaphore(maxConcurrency);
                    log.info("Initialized LDA semaphore with maxConcurrency: {}", maxConcurrency);
                }
            }
        }
    }

    /**
     * Sends the email using Dovecot LDA.
     *
     * @return DovecotLdaClient instance.
     */
    public DovecotLdaClient send() {
        relaySession.getSession().getSessionTransactionList().addEnvelope(new EnvelopeTransactionList());

        if (!relaySession.getSession().getEnvelopes().isEmpty()) {
            // Read max attempts from dovecot config; default to 1 if not present or invalid.
            int maxAttempts = Math.toIntExact(Config.getServer().getDovecot().getInlineSaveMaxAttempts());
            if (maxAttempts < 1) {
                maxAttempts = 1;
            }

            // Get retry delay from config, default to 0 if not present
            int retryDelay = Math.toIntExact(Config.getServer().getDovecot().getInlineSaveRetryDelay());

            Pair<Integer, String> result = null;
            if (relaySession.getSession().isInbound()) {
                // Attempt per-recipient deliveries with retries.
                for (String recipient : relaySession.getSession().getEnvelopes().getLast().getRcpts()) {
                    // Each recipient has its own result: one whose delivery cannot be started has none.
                    result = null;
                    for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                        try {
                            if (attempt > 1 && retryDelay > 0) {
                                Sleep.nap(retryDelay);
                            }
                            result = callDovecotLda(recipient);

                            if (result.getKey() == 0) {
                                if (attempt == 1) {
                                    log.info("Dovecot-LDA delivery successful for recipient: {}", recipient);
                                } else {
                                    log.info("Dovecot-LDA delivery successful for recipient: {} after {} attempts", recipient, attempt);
                                }
                                break; // success
                            } else {
                                if (attempt < maxAttempts) {
                                    log.warn("Attempt {} of {} Dovecot-LDA delivery failed for recipient: {} exitCode={} error={} (will retry)", attempt, maxAttempts, recipient, result.getKey(), StringUtils.abbreviate(result.getValue(), 500));
                                } else {
                                    log.error("Attempt {} of {} Dovecot-LDA delivery failed for recipient: {} exitCode={} error={} (giving up)", attempt, maxAttempts, recipient, result.getKey(), StringUtils.abbreviate(result.getValue(), 500));
                                }
                            }
                        } catch (IOException | InterruptedException e) {
                            if (attempt < maxAttempts) {
                                log.warn("Attempt {} of {} Dovecot-LDA delivery threw exception for recipient: {} message={} (will retry)", attempt, maxAttempts, recipient, e.getMessage());
                            } else {
                                log.error("Attempt {} of {} Dovecot-LDA delivery threw exception for recipient: {} message={} (giving up)", attempt, maxAttempts, recipient, e.getMessage());
                            }
                        }
                    }

                    // Record transaction result for this recipient.
                    if (result == null || result.getKey() != 0) {
                        int exitCode = result != null ? result.getKey() : -1;
                        String response = (exitCode == 67)
                                ? SmtpResponses.DOVECOT_LDA_USER_UNKNOWN_550
                                : SmtpResponses.DOVECOT_LDA_FAILED_550;
                        relaySession.getSession().getSessionTransactionList().getEnvelopes().getLast().addTransaction("RCPT", "RCPT TO:<" + recipient + ">", response, true);
                    } else {
                        relaySession.getSession().getSessionTransactionList().getEnvelopes().getLast().addTransaction("RCPT", "RCPT TO:<" + recipient + ">", SmtpResponses.DOVECOT_LDA_SUCCESS_250, false);
                    }
                }
            } else {
                // Outbound: single sender delivery, with retries.
                String sender = relaySession.getSession().getEnvelopes().getLast().getMail();

                for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                    try {
                        if (attempt > 1 && retryDelay > 0) {
                            Sleep.nap(retryDelay);
                        }
                        result = callDovecotLda(sender);

                        if (result.getKey() == 0) {
                            if (attempt == 1) {
                                log.info("Dovecot-LDA delivery successful for sender: {}", sender);
                            } else {
                                log.info("Dovecot-LDA delivery successful for sender: {} after {} attempts", sender, attempt);
                            }
                            break; // success
                        } else {
                            if (attempt < maxAttempts) {
                                log.warn("Attempt {} of {} Dovecot-LDA delivery failed for sender: {} exitCode={} error={} (will retry)", attempt, maxAttempts, sender, result.getKey(), StringUtils.abbreviate(result.getValue(), 500));
                            } else {
                                log.error("Attempt {} of {} Dovecot-LDA delivery failed for sender: {} exitCode={} error={} (giving up)", attempt, maxAttempts, sender, result.getKey(), StringUtils.abbreviate(result.getValue(), 500));
                            }
                        }
                    } catch (IOException | InterruptedException e) {
                        if (attempt < maxAttempts) {
                            log.warn("Attempt {} of {} Dovecot-LDA delivery threw exception for sender: {} message={} (will retry)", attempt, maxAttempts, sender, e.getMessage());
                        } else {
                            log.error("Attempt {} of {} Dovecot-LDA delivery threw exception for sender: {} message={} (giving up)", attempt, maxAttempts, sender, e.getMessage());
                        }
                    }
                }

                // Record transaction result for sender.
                if (result == null || result.getKey() != 0) {
                    int exitCode = result != null ? result.getKey() : -1;
                    String response = (exitCode == 67)
                            ? SmtpResponses.DOVECOT_LDA_USER_UNKNOWN_550
                            : SmtpResponses.DOVECOT_LDA_FAILED_550;
                    relaySession.getSession().getSessionTransactionList().getEnvelopes().getLast().addTransaction("MAIL", "MAIL FROM:<" + sender + ">", response, true);
                } else {
                    relaySession.getSession().getSessionTransactionList().getEnvelopes().getLast().addTransaction("MAIL", "MAIL FROM:<" + sender + ">", SmtpResponses.DOVECOT_LDA_SUCCESS_250, false);
                }
            }
        } else {
            log.warn("No envelopes found in the last session for Dovecot-LDA delivery.");
        }

        return this;
    }

    /**
     * Calls Dovecot LDA with the given recipient.
     *
     * @param recipient Recipient email address.
     * @return Pair of exit code and error message.
     * @throws IOException          On I/O errors.
     * @throws InterruptedException On process interruption.
     */
    protected Pair<Integer, String> callDovecotLda(String recipient) throws IOException, InterruptedException {
        // Initialize semaphore on first use.
        initializeSemaphore();
        var envelope = relaySession.getSession().getEnvelopes().getFirst();

        // Check for chaos headers if enabled and present.
        if (Config.getServer().isChaosHeaders() && chaosHeaders != null && chaosHeaders.hasHeaders()) {
            for (MimeHeader header : chaosHeaders.getByValue(ChaosHeaders.TARGET_DOVECOT_LDA_CLIENT)) {
                String recipientParam = header.getParameter("recipient");
                String exitCodeParam = header.getParameter("exitCode");
                String messageParam = header.getParameter("message");

                if (recipientParam != null && exitCodeParam != null && recipientParam.equalsIgnoreCase(recipient)) {
                    // Parse exit code and message parameters.
                    try {
                        int exitCode = Integer.parseInt(exitCodeParam);

                        // Validate exit code is in valid range (0-255 for Unix process exit codes).
                        if (exitCode < 0 || exitCode > 255) {
                            log.warn("Invalid chaos header exitCode value for recipient: {} - exitCode {} is out of range (0-255). Using 1 instead.",
                                     recipient, exitCode);
                            exitCode = 1;
                        }

                        String error = messageParam != null ? messageParam : "";

                        log.debug("Chaos header bypassing Dovecot LDA call for recipient: {} with result: exitCode={} error={}",
                                  recipient, exitCode, error);
                        return Pair.of(exitCode, error);
                    } catch (NumberFormatException e) {
                        log.warn("Invalid chaos header exitCode format for recipient: {} - exitCode parameter '{}' is not a valid integer. Ignoring chaos header.",
                                 recipient, exitCodeParam);
                        // Continue with normal LDA call if chaos header is malformed.
                    }
                }
            }
        }

        // Acquire semaphore before spawning process.
        boolean acquired = ldaSemaphore.tryAcquire(10, TimeUnit.SECONDS);
        if (!acquired) {
            totalLdaConcurrencyFailures.incrementAndGet();
            log.warn("LDA semaphore timeout - too many concurrent LDA processes. Active: {}, Total attempts: {}, Concurrency failures: {}",
                     activeLdaProcesses.get(), totalLdaAttempts.get(), totalLdaConcurrencyFailures.get());
            return Pair.of(75, "LDA concurrency limit reached");  // EX_TEMPFAIL
        }

        Process process = null;
        try {
            activeLdaProcesses.incrementAndGet();
            totalLdaAttempts.incrementAndGet();

            List<String> command = new ArrayList<>();
            command.add(Config.getServer().getDovecot().getSaveLda().getLdaBinary());
            if (StringUtils.isNotBlank(envelope.getMail())) {
                command.add("-f");
                command.add(envelope.getMail());
            }
            command.add("-d");
            command.add(recipient);

            if (StringUtils.isNotBlank(relaySession.getMailbox())) {
                command.add("-m");
                command.add(relaySession.getMailbox());
            }

            log.debug("Running command: {} (active processes: {})", command, activeLdaProcesses.get());

            InputStream message = envelope.openMessageStream();
            if (message == null) {
                throw new IOException("No message source available for Dovecot LDA");
            }
            try {
                process = new ProcessBuilder(command).start();
            } catch (IOException e) {
                message.close();
                throw e;
            }

            // Wait for process to finish with timeout from configuration.
            long timeoutSeconds = Config.getServer().getDovecot().getSaveLda().getLdaTimeoutSeconds();
            Pair<Integer, String> result = run(process, message, timeoutSeconds);
            if (result == null) {
                totalLdaTimeouts.incrementAndGet();
                log.error("LDA process timeout after {} seconds for recipient: {}. Active: {}, Total attempts: {}, Total timeouts: {}",
                         timeoutSeconds, recipient, activeLdaProcesses.get(), totalLdaAttempts.get(), totalLdaTimeouts.get());
                return Pair.of(75, "LDA process timeout");  // EX_TEMPFAIL
            }
            return result;

        } finally {
            activeLdaProcesses.decrementAndGet();
            ldaSemaphore.release();

            // Ensure process is destroyed if still running.
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    /**
     * Writes a message to an LDA process and reads what it prints while it runs, so neither side
     * waits on a full pipe, and ends it once it has run as long as allowed, even if it never reads
     * the message.
     *
     * @param process        LDA process.
     * @param message        Message to write to it, closed once written.
     * @param timeoutSeconds Longest it may run.
     * @return Exit code and error output, or standard output if there is none; null on timeout.
     * @throws IOException          If the message could not be read; the process is ended unfinished.
     * @throws InterruptedException On interruption.
     */
    static Pair<Integer, String> run(Process process, InputStream message, long timeoutSeconds)
            throws IOException, InterruptedException {
        CompletableFuture<String> errors = drain(process.getErrorStream());
        CompletableFuture<String> output = drain(process.getInputStream());
        AtomicReference<IOException> unread = new AtomicReference<>();
        Thread writer = Thread.ofVirtual().name("robin-lda-input").start(() -> write(process, message, unread));
        try {
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                return null;
            }
            writer.join(TimeUnit.SECONDS.toMillis(OUTPUT_WAIT_SECONDS));
            if (unread.get() != null) {
                throw unread.get();
            }
            String error = printed(errors);
            return Pair.of(process.exitValue(), StringUtils.isBlank(error) ? printed(output) : error);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private static void write(Process process, InputStream message, AtomicReference<IOException> unread) {
        byte[] buffer = new byte[8192];
        try (message; OutputStream input = process.getOutputStream()) {
            while (true) {
                int read;
                try {
                    read = message.read(buffer);
                } catch (IOException e) {
                    // Ended before its input is closed, so a message cut short is not delivered.
                    process.destroyForcibly();
                    unread.set(e);
                    return;
                }
                if (read < 0) {
                    return;
                }
                input.write(buffer, 0, read);
            }
        } catch (IOException e) {
            // The process stopped reading; its exit code tells why.
            log.debug("LDA process input closed early: {}", e.getMessage());
        }
    }

    /**
     * Reads a process's output as it is printed, keeping only its first {@value #MAX_OUTPUT_BYTES} bytes.
     */
    private static CompletableFuture<String> drain(InputStream stream) {
        return CompletableFuture.supplyAsync(() -> {
            ByteArrayOutputStream kept = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            try (stream) {
                int read;
                while ((read = stream.read(buffer)) >= 0) {
                    kept.write(buffer, 0, Math.max(0, Math.min(read, MAX_OUTPUT_BYTES - kept.size())));
                }
            } catch (IOException e) {
                log.debug("LDA process output closed: {}", e.getMessage());
            }
            return kept.toString(StandardCharsets.UTF_8);
        }, command -> Thread.ofVirtual().name("robin-lda-output").start(command));
    }

    private static String printed(CompletableFuture<String> output) throws InterruptedException {
        try {
            // A process it started may still hold the output open after it exits.
            return output.get(OUTPUT_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (ExecutionException | TimeoutException e) {
            return "";
        }
    }
}
