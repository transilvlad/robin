package com.mimecast.robin.smtp;

/**
 * SMTP response code constants.
 *
 * <p>This class contains all SMTP response codes and messages used throughout the application.
 * Responses are organized by category: success codes (2xx), authentication codes (3xx),
 * temporary failure codes (4xx), and permanent failure codes (5xx).
 */
public final class SmtpResponses {

    private SmtpResponses() {
        // Utility class.
    }

    // ========== 2xx Success Codes ==========

    /**
     * 214 Help message.
     */
    public static final String HELP_214 = "214 ";

    /**
     * 220 Service ready - initial greeting.
     */
    public static final String GREETING_220 = "220 %s Robin ready at %s with ESMTP; %s";

    /**
     * 220 Ready for TLS handshake.
     */
    public static final String READY_HANDSHAKE_220 = "220 Ready for handshake [%s]";

    /**
     * 220 XCLIENT response with ESMTP.
     */
    public static final String XCLIENT_ESMTP_220 = "220 %s ESMTP; %s";

    /**
     * 221 Closing connection.
     */
    public static final String CLOSING_221 = "221 2.0.0 Closing connection";

    /**
     * 235 Authentication successful.
     */
    public static final String AUTH_SUCCESS_235 = "235 2.7.0 Authorized";

    /**
     * 250 Welcome message for single-line response.
     */
    public static final String WELCOME_250 = "250 ";

    /**
     * 250 Welcome message prefix for multi-line EHLO response.
     */
    public static final String WELCOME_250_MULTILINE = "250-";

    /**
     * 250 Extension advertisement separator (multi-line).
     */
    public static final String ADVERT_250_MULTILINE = "250-";

    /**
     * 250 Extension advertisement separator (last line).
     */
    public static final String ADVERT_250_LAST = "250 ";

    /**
     * 250 Sender OK.
     */
    public static final String SENDER_OK_250 = "250 2.1.0 Sender OK [%s]";

    /**
     * 250 Recipient OK.
     */
    public static final String RECIPIENT_OK_250 = "250 2.1.5 Recipient OK [%s]";

    /**
     * 250 All clear (RSET response).
     */
    public static final String ALL_CLEAR_250 = "250 2.0.0 All clear";

    /**
     * 250 Received OK (DATA response).
     */
    public static final String RECEIVED_OK_250 = "250 2.0.0 Received OK [%s]";

    /**
     * 250 Chunk OK (BDAT response).
     */
    public static final String CHUNK_OK_250 = "250 2.0.0 Chunk OK [%s]";

    /**
     * 250 Chunk OK (BDAT response).
     */
    public static final String DOVECOT_LDA_SUCCESS_250 = "250 Dovecot-LDA delivery successful";

    // ========== 3xx Intermediate Codes ==========

    /**
     * 334 AUTH challenge - Payload.
     */
    public static final String AUTH_PAYLOAD_334 = "334 UGF5bG9hZDo";

    /**
     * 334 AUTH challenge - Username.
     */
    public static final String AUTH_USERNAME_334 = "334 VXNlcm5hbWU6";

    /**
     * 334 AUTH challenge - Password.
     */
    public static final String AUTH_PASSWORD_334 = "334 UGFzc3dvcmQ6";

    /**
     * 354 Start mail input.
     */
    public static final String READY_WILLING_354 = "354 Ready and willing";

    // ========== 4xx Temporary Failure Codes ==========

    /**
     * 451 Internal server error.
     */
    public static final String INTERNAL_ERROR_451 = "451 4.3.2 Internal server error [%s]";

    /**
     * 454 Temporary authentication failure, such as while the authentication backend is unavailable.
     */
    public static final String AUTH_TEMPORARY_FAILURE_454 = "454 4.7.0 Temporary authentication failure [%s]";

    /**
     * 452 Envelope limit exceeded.
     */
    public static final String ENVELOPE_LIMIT_EXCEEDED_452 = "452 4.5.3 Envelope limit exceeded [%s]";

    /**
     * 452 Too many recipients.
     */
    public static final String RECIPIENTS_LIMIT_EXCEEDED_452 = "452 4.5.3 Recipients limit exceeded [%s]";

    /**
     * 421 Command or session took too long.
     */
    public static final String TIMEOUT_421 = "421 4.4.2 Timeout";

    /**
     * 421 Too many connections on this node.
     */
    public static final String TOO_BUSY_421 = "421 4.3.2 Too busy, try again later";

    /**
     * 421 Too many commands from this connection.
     */
    public static final String TOO_MANY_COMMANDS_421 = "421 4.7.0 Too many commands, try again later";

    // ========== 5xx Permanent Failure Codes ==========

    /**
     * 554 Invalid raw header framing.
     */
    public static final String INVALID_HEADER_FRAMING_554 = "554 5.6.0 Invalid message header framing";

    /**
     * 554 Message with more Received headers than a mail loop is assumed at.
     */
    public static final String TOO_MANY_HOPS_554 = "554 5.4.6 Too many hops, mail loop suspected [%s]";

    /**
     * 554 Lone dot line next to a bare CR or LF, which lenient servers take as the end of DATA.
     */
    public static final String BARE_LINE_ENDING_DOT_554 = "554 5.6.0 Bare CR or LF next to a lone dot line";

    /**
     * 554 Message line too long.
     */
    public static final String LINE_TOO_LONG_554 = "554 5.6.0 Message line too long";

    /**
     * 500 Command line too long.
     */
    public static final String LINE_TOO_LONG_500 = "500 5.5.2 Line too long";

    /**
     * 500 Syntax error.
     */
    public static final String SYNTAX_ERROR_500 = "500 Syntax error";

    /**
     * 500 Unrecognized command.
     */
    public static final String UNRECOGNIZED_CMD_500 = "500 5.3.3 Unrecognized command";

    /**
     * 501 Invalid arguments.
     */
    public static final String INVALID_ARGS_501 = "501 5.5.4 Invalid arguments";

    /**
     * 501 Invalid address format.
     */
    public static final String INVALID_ADDRESS_501 = "501 5.1.3 Invalid address format";

    /**
     * 503 MAIL inside an open transaction.
     */
    public static final String NESTED_MAIL_503 = "503 5.5.1 Nested MAIL command [%s]";

    /**
     * 503 RCPT, DATA or BDAT outside a transaction.
     */
    public static final String NEED_MAIL_503 = "503 5.5.1 Need MAIL command [%s]";

    /**
     * 503 STARTTLS once TLS is active (RFC 3207 4.2).
     */
    public static final String TLS_ALREADY_ACTIVE_503 = "503 5.5.1 TLS already active";

    /**
     * 504 Unrecognized authentication mechanism.
     */
    public static final String UNRECOGNIZED_AUTH_504 = "504 5.7.4 Unrecognized authentication mechanism";

    /**
     * 530 Authentication required to relay mail.
     */
    public static final String AUTH_REQUIRED_530 = "530 5.7.57 Authentication required to relay mail [%s]";

    /**
     * 535 Authentication failed.
     */
    public static final String AUTH_FAILED_535 = "535 5.7.1 Unauthorized";

    /**
     * 538 Authentication not supported.
     */
    public static final String AUTH_NOT_SUPPORTED_538 = "538 5.7.1 Authentication not supported";

    /**
     * 538 Connection not secured.
     */
    public static final String CONNECTION_NOT_SECURED_538 = "538 5.7.1 Connection not secured";

    /**
     * 541 Spam detected.
     */
    public static final String SPAM_FOUND_550 = "541 5.7.1 Spam detected [%s]";

    /**
     * 550 Message rejected by external scanner policy.
     */
    public static final String SCANNER_REJECTED_550 = "550 5.7.1 Message rejected by scanner policy [%s]";

    /**
     * 451 Message deferred by external scanner policy.
     */
    public static final String SCANNER_DEFERRED_451 = "451 4.7.1 Message deferred by scanner policy [%s]";

    /**
     * 550 Domain not served here.
     */
    public static final String UNKNOWN_DOMAIN_550 = "550 5.1.2 Domain not served here [%s]";

    /**
     * 550 Unknown destination mailbox address.
     */
    public static final String UNKNOWN_MAILBOX_550 = "550 5.1.1 Unknown destination mailbox address [%s]";

    /**
     * 550 Service unavailable.
     */
    public static final String LISTED_CLIENT_550 = "550 5.7.1 Service unavailable; client IP blocked by RBL [%s]";

    /**
     * 550 Dovecot-LDA delivery failed.
     */
    public static final String DOVECOT_LDA_FAILED_550 = "550 Dovecot-LDA delivery failed";

    /**
     * 550 Dovecot-LDA user unknown (exit code 67).
     */
    public static final String DOVECOT_LDA_USER_UNKNOWN_550 = "550 Dovecot-LDA user unknown";

    /**
     * 552 Message size limit exceeded.
     */
    public static final String MESSAGE_SIZE_LIMIT_EXCEEDED_552 = "552 5.3.4 Message size limit exceeded [%s]";

    /**
     * 554 Virus detected.
     */
    public static final String VIRUS_FOUND_550 = "554 5.7.1 Virus detected [%s]";

    /**
     * 554 8-bit message for a next hop without 8BITMIME (RFC 6152 section 3).
     */
    public static final String CONVERSION_NOT_SUPPORTED_554 = "554 5.6.3 Conversion required but not supported";

    /**
     * 554 No valid recipients.
     */
    public static final String NO_VALID_RECIPIENTS_554 = "554 5.5.1 No valid recipients [%s]";

    /**
     * 554 Bounced by the queue administrator (DSN diagnostic for POST /client/queue/bounce).
     */
    public static final String QUEUE_ADMIN_BOUNCE_554 = "554 5.0.0 Message bounced by the queue administrator";
}
