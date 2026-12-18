package com.mimecast.robin.smtp.security;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ProxyProtocolTest {
    private static final byte[] V2_SIGNATURE = {0x0D, 0x0A, 0x0D, 0x0A, 0x00, 0x0D, 0x0A, 0x51, 0x55, 0x49, 0x54, 0x0A};

    private static InetAddress peer() throws IOException {
        return InetAddress.getByName("10.0.0.5");
    }

    private static ByteArrayInputStream stream(byte[] header, String after) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bytes.writeBytes(header);
        bytes.writeBytes(after.getBytes(StandardCharsets.US_ASCII));
        return new ByteArrayInputStream(bytes.toByteArray());
    }

    private static byte[] v1(String line) {
        return (line + "\r\n").getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] v2(int command, int family, byte[] addresses) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bytes.writeBytes(V2_SIGNATURE);
        bytes.write(0x20 | command);
        bytes.write(family << 4 | 1);
        bytes.write(addresses.length >> 8);
        bytes.write(addresses.length & 0xFF);
        bytes.writeBytes(addresses);
        return bytes.toByteArray();
    }

    private static String rest(ByteArrayInputStream in) {
        return new String(in.readAllBytes(), StandardCharsets.US_ASCII);
    }

    @Test
    void versionOneGivesTheClientAndLeavesTheSessionUnread() throws IOException {
        var in = stream(v1("PROXY TCP4 203.0.113.7 10.0.0.1 51000 25"), "EHLO client\r\n");
        assertEquals(InetAddress.getByName("203.0.113.7"), ProxyProtocol.readSource(in, peer()));
        assertEquals("EHLO client\r\n", rest(in));

        in = stream(v1("PROXY TCP6 2001:db8::7 2001:db8::1 51000 25"), "");
        assertEquals(InetAddress.getByName("2001:db8::7"), ProxyProtocol.readSource(in, peer()));
    }

    @Test
    void anIpv4ClientMappedToIpv6IsGivenAsIpv4() throws IOException {
        InetAddress client = InetAddress.getByName("203.0.113.7");
        for (String source : List.of("::ffff:203.0.113.7", "::FFFF:cb00:7107", "0:0:0:0:0:ffff:203.0.113.7")) {
            String line = "PROXY TCP6 " + source + " ::ffff:10.0.0.1 51000 25";
            InetAddress read = ProxyProtocol.readSource(stream(v1(line), ""), peer());
            assertEquals(client, read, line);
            assertInstanceOf(Inet4Address.class, read, line);
        }

        byte[] inet6 = new byte[36];
        inet6[10] = (byte) 0xFF;
        inet6[11] = (byte) 0xFF;
        System.arraycopy(client.getAddress(), 0, inet6, 12, 4);
        InetAddress read = ProxyProtocol.readSource(stream(v2(1, 2, inet6), ""), peer());
        assertEquals(client, read);
        assertInstanceOf(Inet4Address.class, read);
    }

    @Test
    void versionOneUnknownGivesTheBalancer() throws IOException {
        var in = stream(v1("PROXY UNKNOWN"), "QUIT\r\n");
        assertEquals(peer(), ProxyProtocol.readSource(in, peer()));
        assertEquals("QUIT\r\n", rest(in));
    }

    @Test
    void versionOneRejectsWhatIsNotAnAddressOfItsFamily() {
        for (String line : List.of("PROXY TCP4 mail.example.com 10.0.0.1 51000 25", "PROXY TCP4 2001:db8::7 10.0.0.1 51000 25",
                "PROXY TCP6 203.0.113.7 10.0.0.1 51000 25", "PROXY UDP4 203.0.113.7 10.0.0.1 51000 25",
                "PROXY TCP4 203.0.113.7 10.0.0.1 51000", "PROXYTCP4 203.0.113.7 10.0.0.1 51000 25",
                "PROXY TCP4 999.1.1.1 10.0.0.1 51000 25", "PROXY TCP4 1.2.3.256 10.0.0.1 51000 25",
                "PROXY TCP6 2001:db8::g 10.0.0.1 51000 25", "PROXY TCP6 2001:db8::7%eth0 10.0.0.1 51000 25")) {
            assertThrows(IOException.class, () -> ProxyProtocol.readSource(stream(v1(line), ""), peer()), line);
        }
    }

    @Test
    void versionOneHeadersAreBoundedAndComplete() {
        assertThrows(IOException.class, () -> ProxyProtocol.readSource(
                stream(("PROXY TCP4 " + "1".repeat(120)).getBytes(StandardCharsets.US_ASCII), "\r\n"), peer()));
        assertThrows(IOException.class, () -> ProxyProtocol.readSource(
                stream("PROXY TCP4 203.0.113.7".getBytes(StandardCharsets.US_ASCII), ""), peer()));
    }

    @Test
    void aSessionWithoutAHeaderIsRefused() {
        assertThrows(IOException.class, () -> ProxyProtocol.readSource(stream(new byte[0], "EHLO client\r\n"), peer()));
        assertThrows(IOException.class, () -> ProxyProtocol.readSource(stream(new byte[0], ""), peer()));
    }

    @Test
    void versionTwoGivesTheClientAndSkipsExtensions() throws IOException {
        byte[] inet = {(byte) 203, 0, 113, 7, 10, 0, 0, 1, (byte) 0xC7, 0x38, 0, 25, 0x04, 0, 1, 'x'};
        var in = stream(v2(1, 1, inet), "EHLO client\r\n");
        assertEquals(InetAddress.getByName("203.0.113.7"), ProxyProtocol.readSource(in, peer()));
        assertEquals("EHLO client\r\n", rest(in));

        byte[] inet6 = new byte[36];
        System.arraycopy(InetAddress.getByName("2001:db8::7").getAddress(), 0, inet6, 0, 16);
        assertEquals(InetAddress.getByName("2001:db8::7"), ProxyProtocol.readSource(stream(v2(1, 2, inet6), ""), peer()));
    }

    @Test
    void versionTwoLocalAndUnspecifiedGiveTheBalancer() throws IOException {
        var in = stream(v2(0, 0, new byte[0]), "QUIT\r\n");
        assertEquals(peer(), ProxyProtocol.readSource(in, peer()));
        assertEquals("QUIT\r\n", rest(in));
        assertEquals(peer(), ProxyProtocol.readSource(stream(v2(1, 0, new byte[0]), ""), peer()));
    }

    @Test
    void versionTwoRejectsMalformedHeaders() {
        byte[] badSignature = v2(1, 1, new byte[12]);
        badSignature[5] = 0x01;
        byte[] badVersion = v2(1, 1, new byte[12]);
        badVersion[12] = 0x11;
        byte[] shortAddresses = v2(1, 1, new byte[8]);
        byte[] cutShort = java.util.Arrays.copyOf(v2(1, 1, new byte[12]), 20);
        byte[] tooLong = v2(1, 1, new byte[12]);
        tooLong[14] = 0x7F;
        for (byte[] header : List.of(badSignature, badVersion, shortAddresses, cutShort, tooLong)) {
            assertThrows(IOException.class, () -> ProxyProtocol.readSource(stream(header, ""), peer()));
        }
    }

    @Test
    void onlyListedBalancersAreTrusted() throws IOException {
        List<WhitelistMatcher.Block> trusted = List.of(WhitelistMatcher.Block.parse("10.0.0.0/24"),
                WhitelistMatcher.Block.parse(" 192.0.2.9 "), WhitelistMatcher.Block.parse("2001:db8::/32"));
        assertTrue(ProxyProtocol.isTrusted(InetAddress.getByName("2001:db8::7"), trusted));
        assertTrue(ProxyProtocol.isTrusted(InetAddress.getByName("10.0.0.5"), trusted));
        assertTrue(ProxyProtocol.isTrusted(InetAddress.getByName("192.0.2.9"), trusted));
        assertFalse(ProxyProtocol.isTrusted(InetAddress.getByName("10.0.1.5"), trusted));
        assertFalse(ProxyProtocol.isTrusted(InetAddress.getByName("10.0.0.5"), List.of()));
    }

    @Test
    void balancersAreAddressesOrBlocksNeverHostNames() {
        for (String entry : List.of("balancer.example.com", "localhost", "10.0.0.0/33", "2001:db8::/129", "10.0.0.0/x",
                "10.0.0.0/8/8", "999.1.1.1", " ")) {
            assertThrows(IllegalArgumentException.class, () -> WhitelistMatcher.Block.parse(entry), entry);
        }
    }
}
