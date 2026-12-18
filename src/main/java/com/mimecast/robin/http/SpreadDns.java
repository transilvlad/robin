package com.mimecast.robin.http;

import com.mimecast.robin.util.FailoverOrder;
import okhttp3.Connection;
import okhttp3.ConnectionPool;
import okhttp3.Dns;
import okhttp3.EventListener;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

import static java.util.concurrent.TimeUnit.MILLISECONDS;

/**
 * Resolves a host name to all its addresses, starting from a different one on each lookup.
 * <p>OkHttp resolves a name for each new connection and tries its addresses in order, moving on when
 * one does not connect. Starting from the next address each time spreads new connections across the
 * servers one name fronts, such as the replicas of a service, instead of sending them all to the first.
 * <p>A server can accept connections and still not answer. An address that did not answer in time is
 * tried last for a minute, so new connections go to the servers that answer while there are any.
 * <p>Build the clients that use it with {@link #clientBuilder(ConnectionPool)}, so they try the addresses
 * in this order and this resolver learns which addresses did not answer in time.
 * <p>A client, and those made from it with {@link OkHttpClient#newBuilder()}, also keep the addresses whose
 * first request on a new connection failed, and try them after all the others until they connect to them
 * again, which they do only once the others fail too. So build a client for each use, with a pool they share,
 * where an address is to take new connections again once its minute is over.
 */
public final class SpreadDns implements Dns {
    private final Dns delegate;
    private final FailoverOrder<InetAddress> addresses;

    // How many addresses each host name had when it was last resolved.
    private final Map<String, Integer> resolved = new ConcurrentHashMap<>();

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
        this(delegate, System::nanoTime);
    }

    SpreadDns(Dns delegate, LongSupplier clock) {
        this.delegate = delegate;
        this.addresses = new FailoverOrder<>(clock);
    }

    @Override
    public List<InetAddress> lookup(String hostname) throws UnknownHostException {
        List<InetAddress> found = delegate.lookup(hostname);
        resolved.put(hostname, found.size());
        return addresses.spread(found);
    }

    /**
     * Gets a builder of clients that use this resolver and the given pool.
     * <p>Fast fallback is off: it would try the IPv6 addresses of a name with both kinds first, whatever
     * the order this resolver gives, so an IPv6 address that accepts connections and does not answer would
     * get every call. Each address instead has an equal share of the connect timeout, at least a second,
     * so one that does not accept connections leaves the others the rest of the time, and is then tried
     * last.
     *
     * @param pool Connections of the client.
     * @return Builder; set the timeouts on it.
     */
    public OkHttpClient.Builder clientBuilder(ConnectionPool pool) {
        return new OkHttpClient.Builder()
                .connectionPool(pool)
                .dns(this)
                .eventListenerFactory(listeners(pool))
                .fastFallback(false)
                .addInterceptor(chain -> chain.withConnectTimeout(
                        connectTimeout(chain.request().url().host(), chain.connectTimeoutMillis()), MILLISECONDS)
                        .proceed(chain.request()));
    }

    /**
     * Gets the time each address of a host name has to accept a connection: an equal share of the
     * client's connect timeout, at least a second.
     *
     * @param hostname     Host name.
     * @param budgetMillis Connect timeout of the client, or 0 for none.
     * @return Connect timeout of each address.
     */
    private int connectTimeout(String hostname, int budgetMillis) {
        // As last resolved for a connection: a call that reuses a kept connection resolves nothing, so
        // a resolver that does not answer does not hold it up.
        Integer count = resolved.get(hostname);
        if (count == null) {
            try {
                count = delegate.lookup(hostname).size();
            } catch (UnknownHostException e) {
                // The connection fails on it too.
                return budgetMillis;
            }
            resolved.put(hostname, count);
        }
        return FailoverOrder.connectTimeout(budgetMillis, count);
    }

    /**
     * Gets the listener of each call of a client that uses this resolver and the given pool. It tells
     * this resolver which addresses did not answer in time, and closes the idle keep-alive connections
     * when it finds one that is not tried last already.
     * <p>An address did not answer in time when connecting to it, or a read or write on its connection,
     * made no progress for the whole of its timeout, or when it got a whole request and gave no response
     * before the call's timeout. A call that runs out of time while its request is still being sent, such
     * as a large message to a busy server that is still taking it, or after the response started, says
     * nothing about the server, so it does not count.
     * <p>The pool reuses an idle connection without resolving the name again, so without closing them
     * each idle connection to a server that stopped answering would hold up a call for the whole timeout.
     * Idle connections to the servers that answer are closed too, which costs them a new connection only,
     * and only once a minute for each server that stops answering, so calls timing out on a server under
     * heavy load do not cost the others their connections each time. Connections in use are left to finish.
     *
     * @param pool Connections of the client.
     * @return Listener factory.
     */
    EventListener.Factory listeners(ConnectionPool pool) {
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
                    timedOut(inetSocketAddress.getAddress(), pool);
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
                    timedOut(failed, pool);
                }
            }
        };
    }

    /**
     * Tries an address that did not answer in time last for a minute, and when it was not tried last
     * already, closes the idle connections of the pool, among which may be some kept to it.
     *
     * @param address Address that did not answer in time.
     * @param pool    Connections of the client.
     */
    private void timedOut(InetAddress address, ConnectionPool pool) {
        if (addresses.failed(address)) {
            pool.evictAll();
        }
    }
}
