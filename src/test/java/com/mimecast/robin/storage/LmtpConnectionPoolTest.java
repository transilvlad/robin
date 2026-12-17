package com.mimecast.robin.storage;

import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.session.Session;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;

class LmtpConnectionPoolTest {

    @Test
    void returnConnectionKeepsConnectionIdleWhileUnderMessageLimit() {
        TestLmtpConnectionPool pool = new TestLmtpConnectionPool(3);
        MessageEnvelope envelope = envelope();

        LmtpConnectionPool.PooledLmtpConnection first = pool.borrow(envelope);
        assertNotNull(first);
        first.recordDeliveredMessage();
        first.recordDeliveredMessage();
        pool.returnConnection(first);

        assertEquals(1, pool.getIdleCount());
        assertEquals(1, pool.getTotalConnections());
        assertEquals(0, pool.getMessageLimitRetirementCount());
        assertEquals(0, pool.closeCount);

        LmtpConnectionPool.PooledLmtpConnection reused = pool.borrow(envelope);
        assertNotNull(reused);
        assertEquals(0, pool.getIdleCount());
        assertEquals(1, pool.getBorrowedCount());
        assertEquals(1, pool.resetCount);
    }

    @Test
    void borrowReplacesIdleConnectionsTheServerClosed() {
        TestLmtpConnectionPool pool = new TestLmtpConnectionPool(10);
        MessageEnvelope envelope = envelope();

        LmtpConnectionPool.PooledLmtpConnection first = pool.borrow(envelope);
        assertNotNull(first);
        pool.returnConnection(first);
        pool.resetSucceeds = false;

        LmtpConnectionPool.PooledLmtpConnection replacement = pool.borrow(envelope);

        assertNotNull(replacement);
        assertNotSame(first, replacement);
        assertEquals(1, pool.closeCount);
        assertEquals(1, pool.getTotalConnections());
        assertEquals(0, pool.getIdleCount());
    }

    @Test
    void returnConnectionRetiresConnectionAtMessageLimit() {
        TestLmtpConnectionPool pool = new TestLmtpConnectionPool(2);
        LmtpConnectionPool.PooledLmtpConnection pooled = pool.borrow(envelope());

        assertNotNull(pooled);
        pooled.recordDeliveredMessage();
        pooled.recordDeliveredMessage();
        pool.returnConnection(pooled);

        assertEquals(0, pool.getIdleCount());
        assertEquals(0, pool.getTotalConnections());
        assertEquals(1, pool.getMessageLimitRetirementCount());
        assertEquals(1, pool.closeCount);
    }

    @Test
    void aServerThatDidNotAcceptIsTriedLastForAMinute() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))) {
            Thread lmtp = new Thread(() -> {
                for (int i = 0; i < 2; i++) {
                    try (Socket accepted = server.accept()) {
                        OutputStream out = accepted.getOutputStream();
                        var in = new BufferedReader(new InputStreamReader(accepted.getInputStream(), StandardCharsets.UTF_8));
                        out.write("220 Ready\r\n".getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        in.readLine();
                        out.write("250 OK\r\n".getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        in.readLine();
                    } catch (Exception ignored) {
                        // The test fails on its own assertions.
                    }
                }
            });
            lmtp.start();

            // Nothing listens on the IPv6 loopback address, so the first server refuses the connection.
            var pool = new LmtpConnectionPool(4, 1, 60, 60, 10, List.of("::1", "127.0.0.1"), server.getLocalPort(), false);
            LmtpConnectionPool.PooledLmtpConnection first = pool.createNewConnection(envelope());
            assertNotNull(first);
            assertEquals(List.of("::1", "127.0.0.1"), first.getConnection().getSession().getMx());
            assertEquals(LmtpConnectionPool.CONNECT_BUDGET_MILLIS / 2, first.getConnection().getSession().getConnectTimeout(),
                    "The servers share one wait, so servers all down cost one, not one each");
            first.getConnection().close();

            LmtpConnectionPool.PooledLmtpConnection second = pool.createNewConnection(envelope());
            assertNotNull(second);
            assertEquals(List.of("127.0.0.1", "::1"), second.getConnection().getSession().getMx(),
                    "The server that did not accept is tried last");
            second.getConnection().close();
            lmtp.join();

            long later = System.nanoTime() + LmtpConnectionPool.FAILED_NANOS;
            assertEquals(List.of("::1", "127.0.0.1"), pool.servers(later), "Then in order again");
        }
    }

    @Test
    void eachServerHasAShareOfTheWaitForANewConnection() {
        assertEquals(LmtpConnectionPool.CONNECT_BUDGET_MILLIS, LmtpConnectionPool.connectTimeout(1));
        assertEquals(LmtpConnectionPool.CONNECT_BUDGET_MILLIS / 3, LmtpConnectionPool.connectTimeout(3));
        assertEquals(1000, LmtpConnectionPool.connectTimeout(100), "At least a second each");
    }

    private static MessageEnvelope envelope() {
        return new MessageEnvelope()
                .setMail("tony@example.com")
                .setRcpts(List.of("pepper@example.com"))
                .setMessage("hello");
    }

    private static final class TestLmtpConnectionPool extends LmtpConnectionPool {
        private int closeCount;
        private int resetCount;
        private boolean resetSucceeds = true;

        private TestLmtpConnectionPool(int maxMessagesPerConnection) {
            super(4, 1, 60, 60, maxMessagesPerConnection, List.of("127.0.0.1"), 24, false);
        }

        @Override
        protected PooledLmtpConnection createNewConnection(MessageEnvelope envelope) {
            Connection connection = new Connection(new Session());
            connection.getSession().addEnvelope(envelope);
            return trackNewConnection(connection, "test");
        }


        @Override
        protected boolean validateConnection(PooledLmtpConnection pooled) {
            return pooled.isValid() && !pooled.hasReachedMessageLimit(getMaxMessagesPerConnection());
        }
        @Override
        protected boolean resetConnection(PooledLmtpConnection pooled) {
            resetCount++;
            return resetSucceeds;
        }

        @Override
        protected void closeConnection(PooledLmtpConnection pooled) {
            closeCount++;
            super.closeConnection(pooled);
        }
    }
}
