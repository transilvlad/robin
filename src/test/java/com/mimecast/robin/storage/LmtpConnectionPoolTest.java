package com.mimecast.robin.storage;

import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.session.Session;
import com.mimecast.robin.util.Sleep;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
    void borrowFailsAtOnceWhenNoServerTakesANewConnection() {
        var pool = new LmtpConnectionPool(4, 30, 60, 60, 10, List.of("127.0.0.1"), 24, false) {
            @Override
            protected PooledLmtpConnection createNewConnection(MessageEnvelope envelope) {
                return null;
            }
        };

        // Nothing is borrowed, so no connection can come back to wait for.
        assertNull(assertTimeoutPreemptively(Duration.ofSeconds(5), () -> pool.borrow(envelope())));
        assertEquals(0, pool.getBorrowedCount());
    }

    @Test
    void borrowWaitsForABorrowedConnectionWhenNoServerTakesANewOne() throws Exception {
        TestLmtpConnectionPool pool = new TestLmtpConnectionPool(3, 30);
        LmtpConnectionPool.PooledLmtpConnection busy = pool.borrow(envelope());
        pool.refuseNewConnections = true;

        Thread delivery = new Thread(() -> {
            Sleep.nap(200);
            pool.returnConnection(busy);
        });
        delivery.start();
        try {
            // The server is at its connection limit, not down: the busy connection serves this delivery.
            assertSame(busy, assertTimeoutPreemptively(Duration.ofSeconds(10), () -> pool.borrow(envelope())));
            assertEquals(0, pool.getBorrowTimeoutCount());
        } finally {
            delivery.join();
        }
    }

    @Test
    void borrowStopsWaitingOnceNoBorrowedConnectionCanComeBack() throws Exception {
        TestLmtpConnectionPool pool = new TestLmtpConnectionPool(3, 30);
        LmtpConnectionPool.PooledLmtpConnection busy = pool.borrow(envelope());
        pool.refuseNewConnections = true;

        Thread delivery = new Thread(() -> {
            Sleep.nap(200);
            pool.invalidate(busy);
        });
        delivery.start();
        try {
            // The server went down under the busy connection too, so the pool timeout is not waited out.
            assertNull(assertTimeoutPreemptively(Duration.ofSeconds(10), () -> pool.borrow(envelope())));
        } finally {
            delivery.join();
        }
    }

    @Test
    void borrowTakesAConnectionThatIsStillBeingReturned() throws Exception {
        TestLmtpConnectionPool pool = new TestLmtpConnectionPool(3, 30);
        pool.returnMillis = 600;
        LmtpConnectionPool.PooledLmtpConnection busy = pool.borrow(envelope());
        pool.refuseNewConnections = true;

        Thread delivery = new Thread(() -> {
            Sleep.nap(200);
            pool.returnConnection(busy);
        });
        delivery.start();
        try {
            assertSame(busy, assertTimeoutPreemptively(Duration.ofSeconds(10), () -> pool.borrow(envelope())));
        } finally {
            delivery.join();
        }
    }

    @Test
    void aConnectionMadeInPlaceOfOneThatFailedItsResetCountsAsBorrowed() throws Exception {
        TestLmtpConnectionPool pool = new TestLmtpConnectionPool(3, 30);
        LmtpConnectionPool.PooledLmtpConnection busy = pool.borrow(envelope());
        pool.refuseNewConnections = true;

        Thread delivery = new Thread(() -> {
            Sleep.nap(200);
            // The server closed the connection, and takes new ones again.
            pool.resetSucceeds = false;
            pool.refuseNewConnections = false;
            pool.returnConnection(busy);
        });
        delivery.start();
        try {
            LmtpConnectionPool.PooledLmtpConnection fresh =
                    assertTimeoutPreemptively(Duration.ofSeconds(10), () -> pool.borrow(envelope()));
            assertNotNull(fresh);
            assertNotSame(busy, fresh);
            assertEquals(1, pool.getBorrowedCount());
            assertEquals(1, pool.getTotalConnections());

            pool.returnConnection(fresh);
            assertEquals(0, pool.getBorrowedCount());
        } finally {
            delivery.join();
        }
    }

    @Test
    void borrowersArrivingTogetherDoNotExceedThePoolSize() throws Exception {
        TestLmtpConnectionPool pool = new TestLmtpConnectionPool(1, 3, 1);
        pool.createMillis = 300;

        // The one that connects holds its connection, so the other has none to wait for within the borrow timeout.
        List<LmtpConnectionPool.PooledLmtpConnection> borrowed = new CopyOnWriteArrayList<>();
        Runnable delivery = () -> {
            LmtpConnectionPool.PooledLmtpConnection pooled = pool.borrow(envelope());
            if (pooled != null) {
                borrowed.add(pooled);
            }
        };
        List<Thread> deliveries = List.of(new Thread(delivery), new Thread(delivery));
        deliveries.forEach(Thread::start);
        for (Thread thread : deliveries) {
            thread.join();
        }

        assertEquals(1, borrowed.size());
        assertEquals(1, pool.getTotalConnections());
        assertEquals(1, pool.getBorrowTimeoutCount());
    }

    @Test
    void aConnectionWhoseGreetingExchangeFailsIsClosed() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            AtomicBoolean closed = new AtomicBoolean();
            Thread lmtp = new Thread(() -> {
                try (Socket accepted = server.accept()) {
                    accepted.setSoTimeout(5000);
                    OutputStream out = accepted.getOutputStream();
                    var in = new BufferedReader(new InputStreamReader(accepted.getInputStream(), StandardCharsets.UTF_8));
                    out.write("220 Ready\r\n".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    // LHLO is answered with a reply that ends before its last line; the next read ends once the client closes.
                    in.readLine();
                    out.write("250-Hello\r\n".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    accepted.shutdownOutput();
                    closed.set(in.readLine() == null);
                } catch (Exception ignored) {
                    // The test fails on its own assertions.
                }
            });
            lmtp.start();

            var pool = new LmtpConnectionPool(4, 1, 60, 60, 10, List.of("127.0.0.1"), server.getLocalPort(), false);
            assertNull(pool.createNewConnection(envelope()));
            lmtp.join();
            assertTrue(closed.get(), "A connection that is not pooled is closed, not left open");
        }
    }

    @Test
    void idleConnectionsToAServerThatHangsDoNotOutlastTheBorrowTimeout() throws Exception {
        List<Socket> accepted = new CopyOnWriteArrayList<>();
        AtomicBoolean hangs = new AtomicBoolean();
        try (ServerSocket server = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))) {
            Thread.ofVirtual().start(() -> {
                try {
                    while (true) {
                        Socket socket = server.accept();
                        accepted.add(socket);
                        Thread.ofVirtual().start(() -> answer(socket, hangs));
                    }
                } catch (Exception ignored) {
                    // The test is over.
                }
            });

            var pool = new LmtpConnectionPool(3, 3, 60, 60, 10, List.of("127.0.0.1"), server.getLocalPort(), false);
            List<LmtpConnectionPool.PooledLmtpConnection> borrowed = List.of(pool.borrow(envelope()), pool.borrow(envelope()), pool.borrow(envelope()));
            borrowed.forEach(pool::returnConnection);
            assertEquals(3, pool.getIdleCount());

            // The read timeout is 30 s, which each connection would wait for RSET and again for QUIT. New ones are answered.
            hangs.set(true);
            LmtpConnectionPool.PooledLmtpConnection fresh =
                    assertTimeoutPreemptively(Duration.ofSeconds(20), () -> pool.borrow(envelope()));
            assertNotNull(fresh);
            assertFalse(borrowed.contains(fresh));
            assertEquals(3, pool.getResetFailureCount());
            assertEquals(1, pool.getTotalConnections());
            borrowed.forEach(pooled -> assertTrue(pooled.getConnection().isClosed()));
            fresh.getConnection().close();
        } finally {
            for (Socket socket : accepted) {
                socket.close();
            }
        }
    }

    /**
     * Greets a client and answers its commands, only the first one once the server hangs.
     */
    private static void answer(Socket socket, AtomicBoolean hangs) {
        try {
            OutputStream out = socket.getOutputStream();
            var in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            out.write("220 Ready\r\n".getBytes(StandardCharsets.UTF_8));
            String line;
            while ((line = in.readLine()) != null) {
                if (!hangs.get() || line.startsWith("LHLO")) {
                    out.write("250 OK\r\n".getBytes(StandardCharsets.UTF_8));
                }
            }
        } catch (Exception ignored) {
            // The client left.
        }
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
        }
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
        private volatile boolean refuseNewConnections;
        private volatile long createMillis;
        private volatile long returnMillis;

        private TestLmtpConnectionPool(int maxMessagesPerConnection) {
            this(maxMessagesPerConnection, 1);
        }

        private TestLmtpConnectionPool(int maxMessagesPerConnection, long borrowTimeoutSeconds) {
            this(4, maxMessagesPerConnection, borrowTimeoutSeconds);
        }

        private TestLmtpConnectionPool(int maxSize, int maxMessagesPerConnection, long borrowTimeoutSeconds) {
            super(maxSize, borrowTimeoutSeconds, 60, 60, maxMessagesPerConnection, List.of("127.0.0.1"), 24, false);
        }

        @Override
        protected PooledLmtpConnection createNewConnection(MessageEnvelope envelope) {
            if (refuseNewConnections) {
                return null;
            }
            Sleep.nap((int) createMillis);
            Connection connection = new Connection(new Session());
            connection.getSession().addEnvelope(envelope);
            return new PooledLmtpConnection(connection, "test") {
                @Override
                void touch() {
                    Sleep.nap((int) returnMillis);
                    super.touch();
                }
            };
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
