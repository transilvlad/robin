package com.mimecast.robin.util;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * Orders the servers of a pool for the next try, those that recently failed last.
 * <p>A server that failed, such as one that did not accept a connection or did not answer in time, is tried last
 * for a minute, after the others in their order, so a server that is down costs one try its timeout, not every try
 * while it is down. All are still tried, so a pool whose servers all failed still gets each a try.
 * <p>The minute is kept on the monotonic clock, so a change of the wall clock neither ends nor extends it. The marks
 * whose minute is over are dropped when another server fails, so at most the servers that failed in the last minute
 * are kept, not those a host name no longer gives.
 *
 * @param <K> Server, such as an address or a host name.
 */
public final class FailoverOrder<K> {

    /**
     * How long a server that failed is tried last.
     */
    public static final long FAILED_NANOS = TimeUnit.MINUTES.toNanos(1);

    private final LongSupplier clock;
    private final AtomicInteger next = new AtomicInteger();

    // Servers that failed in the last minute, with the clock time until which they are tried last.
    private final Map<K, Long> failedUntil = new ConcurrentHashMap<>();

    /**
     * Orders servers by the {@link System#nanoTime()} clock.
     */
    public FailoverOrder() {
        this(System::nanoTime);
    }

    /**
     * Orders servers by the given clock.
     *
     * @param clock Monotonic clock in nanoseconds.
     */
    public FailoverOrder(LongSupplier clock) {
        this.clock = clock;
    }

    /**
     * Gets the time each of the servers tried in turn has to accept a connection: an equal share of the
     * time all of them have together, at least a second, so one that does not accept connections leaves
     * the others the rest of it.
     *
     * @param budgetMillis Time all servers have together, or 0 for no limit.
     * @param servers      Servers to try.
     * @return Time each server has, never more than the budget.
     */
    public static int connectTimeout(int budgetMillis, int servers) {
        return Math.min(budgetMillis, Math.max(1000, budgetMillis / Math.max(1, servers)));
    }

    /**
     * Orders servers as given, then those that failed in the last minute.
     *
     * @param servers Servers in the order to try them.
     * @return Servers to try, in order, as a new list.
     */
    public List<K> order(List<K> servers) {
        List<K> order = new ArrayList<>(servers.size());
        List<K> failed = new ArrayList<>();
        long now = clock.getAsLong();
        for (K server : servers) {
            Long until = failedUntil.get(server);
            if (until != null && until - now > 0) {
                failed.add(server);
            } else {
                if (until != null) {
                    failedUntil.remove(server, until);
                }
                order.add(server);
            }
        }
        order.addAll(failed);
        return order;
    }

    /**
     * Orders servers starting from a different one on each call, to spread tries across them, then those that
     * failed in the last minute.
     *
     * @param servers Servers in turn.
     * @return Servers to try, in order: a new list, or the given one when it has fewer than two.
     */
    public List<K> spread(List<K> servers) {
        if (servers.size() < 2) {
            return servers;
        }
        int start = Math.floorMod(next.getAndIncrement(), servers.size());
        List<K> spread = new ArrayList<>(servers.size());
        spread.addAll(servers.subList(start, servers.size()));
        spread.addAll(servers.subList(0, start));
        return failedUntil.isEmpty() ? spread : order(spread);
    }

    /**
     * Marks a server that failed, so it is tried last for a minute.
     *
     * @param server Server.
     * @return True if it was not tried last already.
     */
    public boolean failed(K server) {
        long now = clock.getAsLong();
        Long until = failedUntil.put(server, now + FAILED_NANOS);
        failedUntil.values().removeIf(other -> other - now <= 0);
        return until == null || until - now <= 0;
    }

    /**
     * Tells whether a server has a mark, over or not.
     *
     * @param server Server.
     * @return True if marked.
     */
    boolean marked(K server) {
        return failedUntil.containsKey(server);
    }
}
