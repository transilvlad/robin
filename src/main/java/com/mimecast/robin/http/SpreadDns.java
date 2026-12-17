package com.mimecast.robin.http;

import okhttp3.Connection;
import okhttp3.Dns;
import okhttp3.EventListener;
import okhttp3.Protocol;
import okhttp3.Response;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * Resolves a host name to all its addresses, starting from a different one on each lookup.
 * <p>OkHttp resolves a name for each new connection and tries its addresses in order, moving on when
 * one does not connect. Starting from the next address each time spreads new connections across the
 * servers one name fronts, such as the replicas of a service, instead of sending them all to the first.
 * <p>A server can accept connections and still not answer. An address that did not answer in time is
 * tried last for a minute, so new connections go to the servers that answer while there are any.
 */
public final class SpreadDns implements Dns {
    static final long SLOW_MILLIS = TimeUnit.MINUTES.toMillis(1);

    private final Dns delegate;
    private final LongSupplier clock;
    private final AtomicInteger next = new AtomicInteger();
    private final Map<InetAddress, Long> slowUntil = new ConcurrentHashMap<>();

    /**
     * Spreads the addresses the system resolver gives.
     */
    public SpreadDns() {
        this(Dns.SYSTEM);
    }

    /**
     * Spreads the addresses another resolver gives.
     *
     * @param delegate Resolver of the addresses.
     */
    public SpreadDns(Dns delegate) {
        this(delegate, System::currentTimeMillis);
    }

    SpreadDns(Dns delegate, LongSupplier clock) {
        this.delegate = delegate;
        this.clock = clock;
    }

    @Override
    public List<InetAddress> lookup(String hostname) throws UnknownHostException {
        List<InetAddress> addresses = delegate.lookup(hostname);
        if (addresses.size() < 2) {
            return addresses;
        }
        int start = Math.floorMod(next.getAndIncrement(), addresses.size());
        List<InetAddress> spread = new ArrayList<>(addresses.size());
        spread.addAll(addresses.subList(start, addresses.size()));
        spread.addAll(addresses.subList(0, start));
        if (slowUntil.isEmpty()) {
            return spread;
        }

        long now = clock.getAsLong();
        List<InetAddress> answering = new ArrayList<>(spread.size());
        List<InetAddress> slow = new ArrayList<>();
        for (InetAddress address : spread) {
            Long until = slowUntil.get(address);
            if (until == null) {
                answering.add(address);
            } else if (until <= now) {
                slowUntil.remove(address, until);
                answering.add(address);
            } else {
                slow.add(address);
            }
        }
        answering.addAll(slow);
        return answering;
    }

    /**
     * Gets the listener that tells this resolver which addresses did not answer in time.
     * <p>Give it to the client that uses this resolver. An address did not answer in time when
     * connecting to it, or a read or write on its connection, made no progress for the whole of
     * its timeout, or when it got a whole request and gave no response before the call's timeout.
     * A call that runs out of time while its request is still being sent, such as a large message
     * to a busy server that is still taking it, or after the response started, says nothing about
     * the server, so it does not count.
     *
     * @return Listener factory.
     */
    public EventListener.Factory timeouts() {
        // okhttp3.Call and okhttp3.Request in full: Dns declares types of its own by those names,
        // which this class inherits.
        return ignored -> new EventListener() {
            private volatile InetAddress address;
            private volatile boolean sent;
            private volatile boolean answered;

            @Override
            public void connectStart(okhttp3.Call call, InetSocketAddress inetSocketAddress, Proxy proxy) {
                // A new connection, as on a retry, replaces any acquired before.
                address = null;
            }

            @Override
            public void connectFailed(okhttp3.Call call, InetSocketAddress inetSocketAddress, Proxy proxy,
                                      Protocol protocol, IOException ioe) {
                if (ioe instanceof SocketTimeoutException && inetSocketAddress.getAddress() != null) {
                    slow(inetSocketAddress.getAddress());
                }
            }

            @Override
            public void connectionAcquired(okhttp3.Call call, Connection connection) {
                address = connection.route().socketAddress().getAddress();
            }

            @Override
            public void requestHeadersStart(okhttp3.Call call) {
                sent = false;
                answered = false;
            }

            @Override
            public void requestHeadersEnd(okhttp3.Call call, okhttp3.Request request) {
                if (request.body() == null) {
                    sent = true;
                }
            }

            @Override
            public void requestBodyEnd(okhttp3.Call call, long byteCount) {
                sent = true;
            }

            @Override
            public void responseHeadersEnd(okhttp3.Call call, Response response) {
                answered = true;
            }

            @Override
            public void callFailed(okhttp3.Call call, IOException ioe) {
                InetAddress failed = address;
                // A socket timeout is a wait with no progress; the call's timeout counts only once the
                // server has the whole request and has not answered it.
                if (failed != null && (ioe instanceof SocketTimeoutException
                        || ioe instanceof InterruptedIOException && sent && !answered)) {
                    slow(failed);
                }
            }
        };
    }

    /**
     * Tries an address last for a minute.
     *
     * @param address Address that did not answer in time.
     */
    void slow(InetAddress address) {
        slowUntil.put(address, clock.getAsLong() + SLOW_MILLIS);
    }
}
