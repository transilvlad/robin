package com.mimecast.robin.smtp.extension.server;

import com.mimecast.robin.main.Foundation;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.SmtpResponses;
import com.mimecast.robin.smtp.connection.ConnectionMock;
import com.mimecast.robin.smtp.verb.Verb;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.naming.ConfigurationException;
import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServerNoopTest {

    @BeforeAll
    static void before() throws ConfigurationException {
        Foundation.init("src/test/resources/cfg/");
    }

    @Test
    void process() throws IOException {
        StringBuilder stringBuilder = new StringBuilder();
        ConnectionMock connection = new ConnectionMock(stringBuilder);

        Verb verb = new Verb("NOOP");

        ServerNoop noop = new ServerNoop();
        boolean process = noop.process(connection, verb);

        assertTrue(process);

        connection.parseLines();
        assertEquals(SmtpResponses.ALL_CLEAR_250 + "\r\n", connection.getLine(1));
    }

    @Test
    void aTransactionInProgressGoesOn() throws IOException {
        StringBuilder stringBuilder = new StringBuilder();
        ConnectionMock connection = new ConnectionMock(stringBuilder);
        connection.getSession().addEnvelope(new MessageEnvelope().setMail("sender@example.com").addRcpt("rcpt@example.com"));

        boolean process = new ServerNoop().process(connection, new Verb("NOOP keep the connection open"));

        assertTrue(process);
        assertEquals(1, connection.getSession().getEnvelopes().size());
        assertEquals("sender@example.com", connection.getSession().getEnvelopes().getLast().getMail());
        assertEquals("rcpt@example.com", connection.getSession().getEnvelopes().getLast().getRcpts().getFirst());

        connection.parseLines();
        assertEquals(SmtpResponses.ALL_CLEAR_250 + "\r\n", connection.getLine(1));
    }
}
