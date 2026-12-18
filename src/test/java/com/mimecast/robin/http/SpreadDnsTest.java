package com.mimecast.robin.http;

import com.mimecast.robin.util.FailoverOrder;
import okhttp3.ConnectionPool;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.SocketPolicy;
import okio.BufferedSink;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.abort;

class SpreadDnsTest {

    @Test
    void eachLookupStartsFromTheNextAddress() throws Exception {
        InetAddress a = InetAddress.getByName("192.0.2.1");
        InetAddress b = InetAddress.getByName("192.0.2.2");
        InetAddress c = InetAddress.getByName("192.0.2.3");
        SpreadDns dns = new SpreadDns(host -> List.of(a, b, c));

        assertEquals(List.of(a, b, c), dns.lookup("pool.example"));
        assertEquals(List.of(b, c, a), dns.lookup("pool.example"));
        assertEquals(List.of(c, a, b), dns.lookup("pool.example"));
        assertEquals(List.of(a, b, c), dns.lookup("pool.example"));
    }

    @Test
    void anAddressThatDidNotConnectInTimeIsTriedLast() throws Exception {
        InetAddress a = InetAddress.getByName("192.0.2.1");
        InetAddress b = InetAddress.getByName("192.0.2.2");
        SpreadDns dns = new SpreadDns(host -> List.of(a, b));
        var call = new OkHttpClient().newCall(new Request.Builder().url("http://pool.example/").build());
        var listener = dns.listeners(new ConnectionPool()).create(call);

        listener.connectFailed(call, new InetSocketAddress(a, 80), Proxy.NO_PROXY, null,
                new SocketException("Connection refused"));
        assertEquals(List.of(a, b), dns.lookup("pool.example"), "One that refused is moved past at once");
        listener.connectFailed(call, new InetSocketAddress(a, 80), Proxy.NO_PROXY, null,
                new SocketTimeoutException("Connect timed out"));
        assertEquals(List.of(b, a), dns.lookup("pool.example"));
        assertEquals(List.of(b, a), dns.lookup("pool.example"), "One that did not connect in time is tried last");
    }

    @Test
    void aServerThatGotTheWholeRequestAndDoesNotAnswerIsTriedLast() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread silent = new Thread(() -> {
                try (Socket accepted = server.accept()) {
                    accepted.getInputStream().transferTo(OutputStream.nullOutputStream());
                } catch (IOException ignored) {
                    // The client gave up.
                }
            });
            silent.start();
            InetAddress other = InetAddress.getByName("192.0.2.1");
            SpreadDns dns = new SpreadDns(host -> List.of(InetAddress.getLoopbackAddress(), other));
            OkHttpClient client = client(dns, new ConnectionPool());

            var call = client.newCall(new Request.Builder().url("http://scanner.test:" + server.getLocalPort() + "/")
                    .post(RequestBody.create("message", MediaType.get("text/plain"))).build());
            assertThrows(InterruptedIOException.class, () -> call.execute().close());
            silent.join(5_000);

            assertTrue(triedLast(dns, InetAddress.getLoopbackAddress()), "The server that does not answer is tried last");
        }
    }

    @Test
    void aLargeRequestStillBeingSentWhenTheCallRunsOutOfTimeDoesNotMarkTheServer() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread reading = new Thread(() -> {
                try (Socket accepted = server.accept()) {
                    accepted.getInputStream().transferTo(OutputStream.nullOutputStream());
                } catch (IOException ignored) {
                    // The client gave up.
                }
            });
            reading.start();
            InetAddress other = InetAddress.getByName("192.0.2.1");
            SpreadDns dns = new SpreadDns(host -> List.of(InetAddress.getLoopbackAddress(), other));
            OkHttpClient client = client(dns, new ConnectionPool());

            // The server takes every byte; sending the message takes longer than the call may.
            RequestBody large = new RequestBody() {
                @Override public MediaType contentType() {
                    return MediaType.get("message/rfc822");
                }

                @Override public void writeTo(BufferedSink sink) throws IOException {
                    for (int i = 0; i < 500; i++) {
                        sink.write(new byte[1024]).flush();
                        try {
                            Thread.sleep(20);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new InterruptedIOException();
                        }
                    }
                }
            };
            var call = client.newCall(new Request.Builder().url("http://scanner.test:" + server.getLocalPort() + "/")
                    .post(large).build());
            assertThrows(IOException.class, () -> call.execute().close());
            reading.join(5_000);

            assertFalse(triedLast(dns, InetAddress.getLoopbackAddress()), "The server taking the message is tried in turn");
        }
    }

    @Test
    void aTimeoutClosesTheIdleConnectionsOnlyWhenItFindsAServerNotAnswering() throws Exception {
        InetAddress loopback = InetAddress.getLoopbackAddress();
        try (MockWebServer answering = new MockWebServer();
             ServerSocket silent = new ServerSocket(0, 2, loopback)) {
            answering.start(loopback, 0);
            Thread taking = new Thread(() -> {
                while (!silent.isClosed()) {
                    try (Socket accepted = silent.accept()) {
                        accepted.getInputStream().transferTo(OutputStream.nullOutputStream());
                    } catch (IOException ignored) {
                        // The client gave up, or the test is over.
                    }
                }
            });
            taking.start();
            // Both servers are at one address, so a timeout of the silent one finds that address not answering.
            SpreadDns dns = new SpreadDns(host -> List.of(loopback));
            ConnectionPool pool = new ConnectionPool();
            OkHttpClient client = client(dns, pool);

            for (int i = 0; i < 2; i++) {
                answering.enqueue(new MockResponse().setBody("answered"));
                try (Response response = client.newCall(new Request.Builder()
                        .url("http://scanner.test:" + answering.getPort() + "/").build()).execute()) {
                    assertEquals("answered", response.body().string());
                }
                assertEquals(1, pool.idleConnectionCount());

                var call = client.newCall(new Request.Builder().url("http://scanner.test:" + silent.getLocalPort() + "/")
                        .post(RequestBody.create("message", MediaType.get("text/plain"))).build());
                assertThrows(InterruptedIOException.class, () -> call.execute().close());
                assertEquals(i == 0 ? 0 : 1, pool.idleConnectionCount(), i == 0
                        ? "Finding the server not answering closes the idle connections"
                        : "Another timeout while it is tried last leaves the idle connections to the others");
            }
        }
    }

    @Test
    void anAddressThatDoesNotAcceptConnectionsLeavesTheNextOneTheRestOfTheConnectTimeout() throws Exception {
        // A documentation address: connections to it are dropped on the way.
        InetAddress silent = InetAddress.getByName("192.0.2.1");
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        try (MockWebServer answering = new MockWebServer()) {
            answering.start(loopback, 0);
            assumeDropped(silent, answering.getPort());
            answering.enqueue(new MockResponse().setBody("answered"));
            SpreadDns dns = new SpreadDns(host -> List.of(silent, loopback));
            OkHttpClient client = dns.clientBuilder(new ConnectionPool()).connectTimeout(4, TimeUnit.SECONDS).build();

            long start = System.nanoTime();
            try (Response response = client.newCall(new Request.Builder()
                    .url("http://scanner.test:" + answering.getPort() + "/").build()).execute()) {
                assertEquals("answered", response.body().string());
            }
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(elapsed < 3500, "The first address had half the 4 second connect timeout, took " + elapsed + " ms");
            assertTrue(triedLast(dns, silent), "Then it is tried last");
        }
    }

    @Test
    void anAddressTakesNewConnectionsAgainOnceItsMinuteIsOver() throws Exception {
        InetAddress v4 = InetAddress.getByName("127.0.0.1");
        InetAddress v6 = InetAddress.getByName("::1");
        try (MockWebServer answering = new MockWebServer(); MockWebServer recovering = new MockWebServer()) {
            start(answering, v4, 0);
            start(recovering, v6, answering.getPort());
            // Takes its first request and does not answer it, then answers.
            recovering.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
            for (int i = 0; i < 6; i++) {
                // Each call opens a new connection, so each resolves the name again.
                answering.enqueue(new MockResponse().setBody("answered").setHeader("Connection", "close"));
                recovering.enqueue(new MockResponse().setBody("answered").setHeader("Connection", "close"));
            }
            AtomicLong clock = new AtomicLong();
            SpreadDns dns = new SpreadDns(host -> List.of(v4, v6), clock::get);
            ConnectionPool pool = new ConnectionPool();
            Request request = new Request.Builder().url("http://scanner.test:" + answering.getPort() + "/").build();

            perUse(dns, pool).newCall(request).execute().close();
            assertThrows(InterruptedIOException.class, () -> perUse(dns, pool).newCall(request).execute().close());
            assertEquals(1, recovering.getRequestCount());
            for (int i = 0; i < 2; i++) {
                perUse(dns, pool).newCall(request).execute().close();
            }
            assertEquals(1, recovering.getRequestCount(), "Tried last for its minute");

            clock.addAndGet(FailoverOrder.FAILED_NANOS + 1);
            for (int i = 0; i < 4; i++) {
                perUse(dns, pool).newCall(request).execute().close();
            }
            assertEquals(3, recovering.getRequestCount(), "Then it takes its share of the new connections again");
        }
    }

    @Test
    void aCallOnAKeptConnectionDoesNotResolveTheNameAgain() throws Exception {
        try (MockWebServer answering = new MockWebServer()) {
            answering.start(InetAddress.getLoopbackAddress(), 0);
            AtomicInteger lookups = new AtomicInteger();
            SpreadDns dns = new SpreadDns(host -> {
                lookups.incrementAndGet();
                return List.of(InetAddress.getLoopbackAddress());
            });
            OkHttpClient client = client(dns, new ConnectionPool());
            Request request = new Request.Builder().url("http://scanner.test:" + answering.getPort() + "/").build();

            answering.enqueue(new MockResponse().setBody("answered"));
            client.newCall(request).execute().close();
            int resolved = lookups.get();
            answering.enqueue(new MockResponse().setBody("answered"));
            client.newCall(request).execute().close();

            assertEquals(1, answering.takeRequest().getSequenceNumber() + answering.takeRequest().getSequenceNumber(),
                    "The second call used the kept connection");
            assertEquals(resolved, lookups.get(), "So a resolver that stopped answering does not hold it up");
        }
    }

    /**
     * Builds a client for one call, as one that scans a message does.
     */
    private static OkHttpClient perUse(SpreadDns dns, ConnectionPool pool) {
        return dns.clientBuilder(pool).callTimeout(1, TimeUnit.SECONDS).build();
    }

    private static void start(MockWebServer server, InetAddress address, int port) {
        try {
            server.start(address, port);
        } catch (IOException e) {
            abort("Needs the IPv4 and IPv6 loopback addresses");
        }
    }

    /**
     * Skips the test where connecting to an address fails at once, as without a route to it, rather than
     * waiting.
     */
    private static void assumeDropped(InetAddress address, int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(address, port), 200);
        } catch (SocketTimeoutException e) {
            return;
        } catch (IOException e) {
            // Refused or unreachable.
        }
        abort("Needs an address whose connections are dropped");
    }

    /**
     * Checks whether an address of two comes last from either start.
     */
    private static boolean triedLast(SpreadDns dns, InetAddress address) throws Exception {
        return dns.lookup("scanner.test").getLast().equals(address) && dns.lookup("scanner.test").getLast().equals(address);
    }

    private static OkHttpClient client(SpreadDns dns, ConnectionPool pool) {
        return dns.clientBuilder(pool)
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                // Long enough for a call in a JVM busy with other tests to connect and send its request.
                .callTimeout(5, TimeUnit.SECONDS)
                .build();
    }
}
