package com.mimecast.robin.smtp.extension.server;

import com.mimecast.robin.smtp.SmtpResponses;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.verb.Verb;

import java.io.IOException;

/**
 * NOOP extension processor.
 */
public class ServerNoop extends ServerProcessor {

    /**
     * NOOP processor.
     *
     * @param connection Connection instance.
     * @param verb       Verb instance.
     * @return Boolean.
     * @throws IOException Unable to communicate.
     */
    @Override
    public boolean process(Connection connection, Verb verb) throws IOException {
        super.process(connection, verb);

        // Changes nothing, whatever its argument, so a transaction in progress goes on (RFC 5321 4.1.1.9).
        connection.write(SmtpResponses.ALL_CLEAR_250);

        return true;
    }
}
