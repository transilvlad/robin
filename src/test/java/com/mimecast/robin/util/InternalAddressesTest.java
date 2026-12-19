package com.mimecast.robin.util;

import com.google.common.net.InetAddresses;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InternalAddressesTest {

    @ParameterizedTest
    @ValueSource(strings = {"0.0.0.0", "127.0.0.1", "10.1.2.3", "172.16.0.1", "192.168.0.1", "169.254.1.1",
            "::", "::1", "fe80::1", "fec0::1", "fc00::1", "fd12:3456::1"})
    void localAddressesAreLocalAndNotPublic(String address) {
        assertTrue(InternalAddresses.isLocal(InetAddresses.forString(address)), address);
        assertTrue(InternalAddresses.isNonPublic(InetAddresses.forString(address)), address);
    }

    @ParameterizedTest
    @ValueSource(strings = {"224.0.0.1", "0.1.2.3", "100.64.0.1", "100.127.255.254", "ff02::1"})
    void multicastThisNetworkAndSharedAddressesAreNotPublicButNotLocal(String address) {
        assertFalse(InternalAddresses.isLocal(InetAddresses.forString(address)), address);
        assertTrue(InternalAddresses.isNonPublic(InetAddresses.forString(address)), address);
    }

    @ParameterizedTest
    @ValueSource(strings = {"192.0.0.8", "198.18.0.1", "198.19.255.254", "240.0.0.1", "255.255.255.255",
            "64:ff9b::7f00:1", "64:ff9b::10.1.2.3", "2002:a01:203::1", "2002:c0a8:1::", "::10.1.2.3", "::127.0.0.1"})
    void reservedAddressesAndInternalOnesCarriedInAnIPv6AddressAreNotPublic(String address) {
        assertTrue(InternalAddresses.isNonPublic(InetAddresses.forString(address)), address);
    }

    @ParameterizedTest
    @ValueSource(strings = {"192.0.2.25", "8.8.8.8", "100.63.255.255", "100.128.0.1", "2001:db8::25", "fbff::1",
            "192.0.1.1", "198.17.255.255", "198.20.0.1", "223.255.255.255",
            "64:ff9b::808:808", "2002:808:808::1", "::8.8.8.8"})
    void publicAddressesAreNeither(String address) {
        assertFalse(InternalAddresses.isLocal(InetAddresses.forString(address)), address);
        assertFalse(InternalAddresses.isNonPublic(InetAddresses.forString(address)), address);
    }
}
