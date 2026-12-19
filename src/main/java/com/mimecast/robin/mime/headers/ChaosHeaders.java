package com.mimecast.robin.mime.headers;

import com.mimecast.robin.mime.EmailParser;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Chaos headers container for testing exception scenarios.
 *
 * <p>This class provides access to X-Robin-Chaos headers from parsed emails.
 * The chaos headers feature allows testing of exception scenarios by forcing
 * storage processors to return predefined results without performing their
 * normal processing logic.
 *
 * <p>The value format is: {@code ClassName; param1=value1; param2=value2}
 * where ClassName represents the implementation class where the action occurs.
 *
 * <p>Example usage:
 * <pre>
 * ChaosHeaders chaosHeaders = new ChaosHeaders(emailParser);
 * List&lt;MimeHeader&gt; ldaHeaders = chaosHeaders.getByValue("DovecotLdaClient");
 * </pre>
 *
 * <p><strong>WARNING:</strong> This feature is intended for testing purposes only.
 * Do NOT enable in production environments. See documentation for configuration details.
 *
 * @see EmailParser
 * @see MimeHeader
 * @see com.mimecast.robin.storage.StorageProcessor#getForcedReturnValue(EmailParser)
 */
public class ChaosHeaders {

    /**
     * Header name for chaos testing.
     */
    public static final String HEADER_NAME = "X-Robin-Chaos";

    /**
     * Target class name for LocalStorageClient chaos headers.
     */
    public static final String TARGET_LOCAL_STORAGE_CLIENT = "LocalStorageClient";

    /**
     * Target class name for DovecotLdaClient chaos headers.
     */
    public static final String TARGET_DOVECOT_LDA_CLIENT = "DovecotLdaClient";

    /**
     * Target for Dovecot LMTP delivery chaos testing.
     * <p>Fails delivery for the named recipient before LMTP is attempted, sending it through the configured
     * failure behaviour (retry queue or bounce).
     * <p>Example: {@code X-Robin-Chaos: DovecotLmtp; recipient=pepper@example.com}
     */
    public static final String TARGET_DOVECOT_LMTP = "DovecotLmtp";

    /**
     * Target for the relay queue refusing a message's relay sessions, as when its database is down.
     * <p>The queue takes none of them, and the message is refused with a temporary failure.
     * <p>Example: {@code X-Robin-Chaos: PersistentQueue}
     */
    public static final String TARGET_PERSISTENT_QUEUE = "PersistentQueue";

    /**
     * Target for a ClamAV scan that fails, as when ClamAV cannot be reached; its {@code onFailure} applies.
     * <p>Example: {@code X-Robin-Chaos: ClamAVClient}
     */
    public static final String TARGET_CLAMAV_CLIENT = "ClamAVClient";

    /**
     * Target for an Rspamd scan that fails, as when Rspamd cannot be reached; its {@code onFailure} applies.
     * <p>Example: {@code X-Robin-Chaos: RspamdClient}
     */
    public static final String TARGET_RSPAMD_CLIENT = "RspamdClient";

    /**
     * Target for Robin's DKIM signer failing for a signing domain, or every one without {@code domain}.
     * <p>Example: {@code X-Robin-Chaos: DkimSigner; domain=example.com}
     */
    public static final String TARGET_DKIM_SIGNER = "DkimSigner";

    /**
     * List of chaos headers found in the email.
     */
    private final List<MimeHeader> headers = new ArrayList<>();
    
    /**
     * Constructs a new ChaosHeaders instance from an EmailParser.
     * 
     * @param parser EmailParser instance containing parsed headers.
     */
    public ChaosHeaders(EmailParser parser) {
        if (parser != null && parser.getHeaders() != null) {
            headers.addAll(parser.getHeaders().getAll(HEADER_NAME));
        }
    }
    
    /**
     * Gets all chaos headers.
     * 
     * @return List of MimeHeader instances for chaos headers.
     */
    public List<MimeHeader> getHeaders() {
        return new ArrayList<>(headers);
    }
    
    /**
     * Gets chaos headers filtered by clean value (class name).
     * <p>Note: Matching is case-insensitive for convenience.
     *
     * @param value The class name to filter by (e.g., "LocalStorageClient", "DovecotLdaClient").
     * @return List of MimeHeader instances matching the value, or empty list if none found.
     */
    public List<MimeHeader> getByValue(String value) {
        if (value == null) {
            return new ArrayList<>();
        }

        return headers.stream()
                .filter(h -> value.equalsIgnoreCase(h.getCleanValue()))
                .collect(Collectors.toList());
    }
    
    /**
     * Checks if chaos headers are present.
     * 
     * @return True if at least one chaos header exists, false otherwise.
     */
    public boolean hasHeaders() {
        return !headers.isEmpty();
    }
}
