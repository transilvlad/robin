package com.mimecast.robin.http;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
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
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
    void oneAddressIsLeftAsItIs() throws Exception {
        InetAddress a = InetAddress.getByName("192.0.2.1");
        assertEquals(List.of(a), new SpreadDns(host -> List.of(a)).lookup("single.example"));
    }

    @Test
    void anAddressThatTimedOutIsTriedLastForAMinute() throws Exception {
        InetAddress a = InetAddress.getByName("192.0.2.1");
        InetAddress b = InetAddress.getByName("192.0.2.2");
        InetAddress c = InetAddress.getByName("192.0.2.3");
        AtomicLong now = new AtomicLong(1_000);
        SpreadDns dns = new SpreadDns(host -> List.of(a, b, c), now::get);

        dns.slow(b);
        assertEquals(List.of(a, c, b), dns.lookup("pool.example"));
        assertEquals(List.of(c, a, b), dns.lookup("pool.example"), "Still spread over the others");
        assertEquals(List.of(c, a, b), dns.lookup("pool.example"));

        now.addAndGet(SpreadDns.SLOW_MILLIS);
        assertEquals(List.of(a, b, c), dns.lookup("pool.example"), "Back in turn after a minute");
    }

    @Test
    void whenEveryAddressTimedOutAllAreStillTried() throws Exception {
        InetAddress a = InetAddress.getByName("192.0.2.1");
        InetAddress b = InetAddress.getByName("192.0.2.2");
        SpreadDns dns = new SpreadDns(host -> List.of(a, b), () -> 1_000);

        dns.slow(a);
        dns.slow(b);
        assertEquals(List.of(a, b), dns.lookup("pool.example"));
        assertEquals(List.of(b, a), dns.lookup("pool.example"));
    }

    @Test
    void anAddressThatDidNotConnectInTimeIsTriedLast() throws Exception {
        InetAddress a = InetAddress.getByName("192.0.2.1");
        InetAddress b = InetAddress.getByName("192.0.2.2");
        SpreadDns dns = new SpreadDns(host -> List.of(a, b), () -> 1_000);
        var call = new OkHttpClient().newCall(new Request.Builder().url("http://pool.example/").build());
        var listener = dns.timeouts().create(call);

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
            OkHttpClient client = client(dns);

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
            OkHttpClient client = client(dns);

            // The server takes every byte; sending the message takes longer than the call may.
            RequestBody large = new RequestBody() {
                @Override public MediaType contentType() {
                    return MediaType.get("message/rfc822");
                }

                @Override public void writeTo(BufferedSink sink) throws IOException {
                    for (int i = 0; i < 100; i++) {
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

    /**
     * Checks whether an address of two comes last from either start.
     */
    private static boolean triedLast(SpreadDns dns, InetAddress address) throws Exception {
        return dns.lookup("scanner.test").getLast().equals(address) && dns.lookup("scanner.test").getLast().equals(address);
    }

    private static OkHttpClient client(SpreadDns dns) {
        return new OkHttpClient.Builder()
                .dns(dns)
                .eventListenerFactory(dns.timeouts())
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .callTimeout(500, TimeUnit.MILLISECONDS)
                .build();
    }
}
