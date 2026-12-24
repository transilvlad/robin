package com.mimecast.robin.storage;

import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.connection.Connection;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

final class ScannerFailurePolicy {
    private static final Logger log = LogManager.getLogger(ScannerFailurePolicy.class);
    private static final Set<String> ACTIONS = Set.of("continue", "defer", "reject");

    private ScannerFailurePolicy() {
    }

    static String validate(String action) {
        if (!ACTIONS.contains(action)) {
            throw new IllegalArgumentException("Scanner onFailure must be continue, defer or reject");
        }
        return action;
    }

    static boolean apply(Connection connection, MessageEnvelope envelope, String scanner, String configuredAction,
                         Throwable failure) throws IOException {
        String action = validate(configuredAction);
        Throwable cause = failure.getCause() == null ? failure : failure.getCause();
        String failureType = cause instanceof IOException ? "IOException" : cause.getClass().getSimpleName();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("scanner", scanner);
        result.put("state", "failed");
        result.put("action", action.equals("continue") ? "none" : action);
        result.put("handling", action.equals("continue") ? "continued_without_verdict"
                : action.equals("reject") ? "rejected" : "deferred");
        result.put("error", Map.of("code", "scan_failure", "type", failureType));
        envelope.addScanResult(result);
        log.warn("Scanner {} failed; configured onFailure action is {} ({}: {})", scanner, action, failureType,
                cause.getMessage());

        if (action.equals("continue")) {
            return true;
        }
        if (action.equals("reject")) {
            connection.write("550 5.7.1 Message rejected because a required scanner failed");
        } else {
            connection.write("451 4.7.1 Message temporarily deferred because a scanner failed");
        }
        connection.markSmtpResponseSent();
        return false;
    }
}
