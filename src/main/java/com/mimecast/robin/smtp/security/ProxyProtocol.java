package com.mimecast.robin.smtp.security;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Reads the PROXY protocol header a load balancer sends before the SMTP session, versions 1 and 2.
 * <p>The header gives the address of the client the balancer accepted, so limits, blocklists,
 * reputation checks and SPF see the client rather than the balancer. An IPv4 client that a
 * dual-stack balancer gives as an IPv4-mapped IPv6 address is given as its IPv4 address.
 * <p>Only connections from trusted balancers are read this way: anyone else could claim any address.
 *
 * @see <a href="https://www.haproxy.org/download/2.9/doc/proxy-protocol.txt">The PROXY protocol</a>
 */
public final class ProxyProtocol {
    private static final byte[] V2_SIGNATURE = {0x0D, 0x0A, 0x0D, 0x0A, 0x00, 0x0D, 0x0A, 0x51, 0x55, 0x49, 0x54, 0x0A};
    private static final int V1_MAX_LENGTH = 107;
    private static final int V2_MAX_LENGTH = 4096;
    private static final Pattern IPV4 = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");
    private static final Pattern IPV6 = Pattern.compile("[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]*");

    private ProxyProtocol() {
        throw new IllegalStateException("Static class");
    }

    /**
     * Checks if a peer is a balancer whose PROXY protocol header is trusted.
     *
     * @param peer    Address of the connection's peer.
     * @param trusted Trusted addresses and CIDR blocks.
     * @return True if the peer matches an entry.
     */
    public static boolean isTrusted(InetAddress peer, List<String> trusted) {
        for (String entry : trusted) {
            if (entry != null && !entry.isBlank() && WhitelistMatcher.matches(peer, entry)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Reads the header from the start of a connection, consuming it and nothing after it.
     *
     * @param input Connection's input stream, before anything else reads from it.
     * @param peer  Address of the balancer, returned for its own health checks.
     * @return Client address, or the balancer's for a health check or an unknown client.
     * @throws IOException If the header is missing, malformed or cut short.
     */
    public static InetAddress readSource(InputStream input, InetAddress peer) throws IOException {
        DataInputStream in = new DataInputStream(input);
        int first = in.read();
        if (first == 'P') {
            return readV1(in, peer);
        }
        if (first == V2_SIGNATURE[0]) {
            return readV2(in, peer);
        }
        throw new IOException("No PROXY protocol header");
    }

    private static InetAddress readV1(DataInputStream in, InetAddress peer) throws IOException {
        byte[] line = new byte[V1_MAX_LENGTH];
        line[0] = 'P';
        int length = 1;
        while (length < 2 || line[length - 2] != '\r' || line[length - 1] != '\n') {
            if (length == V1_MAX_LENGTH) {
                throw new IOException("PROXY protocol header too long");
            }
            int next = in.read();
            if (next < 0) {
                throw new IOException("PROXY protocol header cut short");
            }
            line[length++] = (byte) next;
        }
        String[] fields = new String(line, 0, length - 2, StandardCharsets.US_ASCII).split(" ", -1);
        if (fields.length < 2 || !fields[0].equals("PROXY")) {
            throw new IOException("Malformed PROXY protocol header");
        }
        if (fields[1].equals("UNKNOWN")) {
            return peer;
        }
        if (fields.length != 6) {
            throw new IOException("Malformed PROXY protocol header");
        }
        Pattern literal = switch (fields[1]) {
            case "TCP4" -> IPV4;
            case "TCP6" -> IPV6;
            default -> throw new IOException("Unsupported PROXY protocol family " + fields[1]);
        };
        if (!literal.matcher(fields[2]).matches()) {
            throw new IOException("Malformed PROXY protocol source address");
        }
        InetAddress source = InetAddress.getByName(fields[2]);
        // A dual-stack balancer sends an IPv4 client as TCP6 from an IPv4-mapped address, such as
        // ::ffff:203.0.113.7, which is read as that IPv4 address, as in version 2.
        if (fields[1].equals("TCP4") && !(source instanceof Inet4Address)) {
            throw new IOException("PROXY protocol source address does not match its family");
        }
        return source;
    }

    private static InetAddress readV2(DataInputStream in, InetAddress peer) throws IOException {
        byte[] header = new byte[16];
        header[0] = V2_SIGNATURE[0];
        in.readFully(header, 1, 15);
        if (!Arrays.equals(header, 0, 12, V2_SIGNATURE, 0, 12) || (header[12] & 0xF0) != 0x20) {
            throw new IOException("Malformed PROXY protocol header");
        }
        int command = header[12] & 0x0F;
        int family = (header[13] & 0xF0) >> 4;
        int length = ((header[14] & 0xFF) << 8) | (header[15] & 0xFF);
        if (length > V2_MAX_LENGTH) {
            throw new IOException("PROXY protocol header too long");
        }
        byte[] addresses = new byte[length];
        in.readFully(addresses);
        if (command == 0) {
            // LOCAL: the balancer's own connection, such as a health check.
            return peer;
        }
        if (command != 1) {
            throw new IOException("Unsupported PROXY protocol command " + command);
        }
        return switch (family) {
            case 1 -> address(addresses, 4, 12);
            case 2 -> address(addresses, 16, 36);
            // UNSPEC or UNIX: no client address to give.
            default -> peer;
        };
    }

    private static InetAddress address(byte[] addresses, int size, int block) throws IOException {
        if (addresses.length < block) {
            throw new IOException("PROXY protocol address block cut short");
        }
        return InetAddress.getByAddress(Arrays.copyOf(addresses, size));
    }
}
