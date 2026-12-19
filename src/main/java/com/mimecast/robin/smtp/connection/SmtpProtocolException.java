package com.mimecast.robin.smtp.connection;

/**
 * Smtp protocol exception.
 *
 * <p>This is thrown when the peer's input can no longer be framed safely, so the rest of it
 * must not be parsed as SMTP commands or message data.
 * <p>It carries the reply the server sends before it closes the connection.
 */
public class SmtpProtocolException extends SmtpException {

    /**
     * SMTP reply to send before closing the connection.
     */
    private final String response;

    /**
     * Constructs a new SmtpProtocolException instance with given SMTP reply.
     *
     * @param response SMTP reply string.
     */
    public SmtpProtocolException(String response) {
        super(response);
        this.response = response;
    }

    /**
     * Gets the SMTP reply to send before closing the connection.
     *
     * @return SMTP reply string.
     */
    public String getResponse() {
        return response;
    }
}
