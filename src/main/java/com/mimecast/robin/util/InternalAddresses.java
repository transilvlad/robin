package com.mimecast.robin.util;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;

/**
 * Classifies IP addresses by whether they belong to a local network or the public Internet.
 */
public final class InternalAddresses {

    private InternalAddresses() {
    }

    /**
     * Checks if an address belongs to the local host or a local network.
     * <p>These are the unspecified, loopback, link-local and private addresses: RFC 1918 and IPv6 site-local
     * and unique local (fc00::/7) ones. They have no meaningful public reverse DNS.
     *
     * @param address IP address.
     * @return True if the address is local.
     */
    public static boolean isLocal(InetAddress address) {
        byte[] bytes = address.getAddress();
        return address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || bytes.length == 16 && (bytes[0] & 0xfe) == 0xfc;
    }

    /**
     * Checks if an address cannot be reached on the public Internet.
     * <p>Besides the {@link #isLocal(InetAddress) local} addresses, these are the multicast addresses, the
     * "this network" block 0.0.0.0/8, the shared address space 100.64.0.0/10 of carrier-grade NAT, the protocol
     * assignments 192.0.0.0/24, the benchmarking block 198.18.0.0/15 and the reserved block 240.0.0.0/4.
     * <p>An IPv6 address that carries an IPv4 address a translator or tunnel sends its packets to, in the NAT64
     * prefix 64:ff9b::/96, the 6to4 prefix 2002::/16 or the IPv4-compatible form ::a.b.c.d, is as public as
     * the address it carries.
     *
     * @param address IP address.
     * @return True if the address is not public.
     */
    public static boolean isNonPublic(InetAddress address) {
        if (isLocal(address) || address.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = address.getAddress();
        if (address instanceof Inet4Address) {
            int first = bytes[0] & 0xff;
            int second = bytes[1] & 0xff;
            return first == 0 || first == 100 && (second & 0xc0) == 64 || first == 192 && second == 0 && bytes[2] == 0
                    || first == 198 && (second & 0xfe) == 18 || first >= 240;
        }
        int carried = carriedIPv4Offset(bytes);
        try {
            return carried >= 0
                    && isNonPublic(InetAddress.getByAddress(Arrays.copyOfRange(bytes, carried, carried + 4)));
        } catch (UnknownHostException e) {
            // Not thrown for four bytes.
            return true;
        }
    }

    /**
     * Finds the IPv4 address an IPv6 address carries.
     *
     * @param bytes IPv6 address.
     * @return Offset of the IPv4 address, or -1 when it carries none.
     */
    private static int carriedIPv4Offset(byte[] bytes) {
        if (bytes[0] == 0x20 && bytes[1] == 0x02) {
            return 2;
        }
        boolean nat64 = bytes[0] == 0 && bytes[1] == 0x64 && (bytes[2] & 0xff) == 0xff && (bytes[3] & 0xff) == 0x9b;
        for (int i = nat64 ? 4 : 0; i < 12; i++) {
            if (bytes[i] != 0) {
                return -1;
            }
        }
        return 12;
    }
}
