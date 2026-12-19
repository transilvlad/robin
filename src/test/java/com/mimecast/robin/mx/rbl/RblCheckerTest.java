package com.mimecast.robin.mx.rbl;

import com.mimecast.robin.mx.util.LocalDnsResolver;
import com.mimecast.robin.scanners.rbl.RblChecker;
import com.mimecast.robin.scanners.rbl.RblResult;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.xbill.DNS.DClass;
import org.xbill.DNS.Lookup;
import org.xbill.DNS.Message;
import org.xbill.DNS.Rcode;
import org.xbill.DNS.Type;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RBL Checker Test.
 * <p>Tests for the RBL Checker utility.
 */
@Isolated // Replaces the default DNS resolver.
class RblCheckerTest {

    private static final String CLEAN_IP = "192.168.1.1";
    private static final String LISTED_IP = "10.0.0.1";
    private static final String INVALID_IP = "999.999.999.999";

    /**
     * Set up test environment with mock DNS resolver.
     */
    @BeforeAll
    static void before() {
        // Set local DNS resolver
        Lookup.setDefaultResolver(new LocalDnsResolver());

        // Set up mock responses for the test RBL domains

        // Listed IP in test-rbl-1.example.com
        LocalDnsResolver.put("1.0.0.10.test-rbl-1.example.com", Type.A, new ArrayList<String>() {{
            add("127.0.0.2");
        }});

        // Listed IP in test-rbl-2.example.com with multiple responses
        LocalDnsResolver.put("1.0.0.10.test-rbl-2.example.com", Type.A, new ArrayList<String>() {{
            add("127.0.0.2");
            add("127.0.0.3");
        }});

        // Clean IP should return no records for all RBLs
    }

    /**
     * Test reverse IP functionality with valid IP.
     */
    @Test
    void testReverseIp() {
        assertEquals("1.1.168.192", RblChecker.reverseIp("192.168.1.1"));
        assertEquals("1.0.0.10", RblChecker.reverseIp("10.0.0.1"));
        assertEquals("1.1.1.127", RblChecker.reverseIp("127.1.1.1"));
    }

    /**
     * Test reverse IP functionality with invalid IP.
     */
    @Test
    void testReverseIpWithInvalidInput() {
        assertThrows(IllegalArgumentException.class, () -> RblChecker.reverseIp("invalid"));
        assertThrows(IllegalArgumentException.class, () -> RblChecker.reverseIp("999.999.999.999"));
        assertThrows(IllegalArgumentException.class, () -> RblChecker.reverseIp(""));
        assertThrows(IllegalArgumentException.class, () -> RblChecker.reverseIp(null));
    }

    /**
     * Test IP validation functionality.
     */
    @Test
    void testIsValidIp() {
        assertTrue(RblChecker.isValidIp("192.168.1.1"));
        assertTrue(RblChecker.isValidIp("10.0.0.1"));
        assertTrue(RblChecker.isValidIp("127.0.0.1"));

        assertFalse(RblChecker.isValidIp("invalid"));
        assertFalse(RblChecker.isValidIp("999.999.999.999"));
        assertFalse(RblChecker.isValidIp(""));
        assertFalse(RblChecker.isValidIp(null));
    }

    /**
     * Test checking a clean IP against a single RBL.
     */
    @Test
    void testCheckCleanIpAgainstSingleRbl() {
        RblResult result = RblChecker.checkIpAgainstRbl(CLEAN_IP, "test-rbl-1.example.com");

        assertNotNull(result);
        assertEquals(CLEAN_IP, result.getIp());
        assertEquals("test-rbl-1.example.com", result.getRblProvider());
        assertFalse(result.isListed());
        assertTrue(result.getResponseRecords().isEmpty());
    }

    /**
     * Test checking a listed IP against a single RBL.
     */
    @Test
    void testCheckListedIpAgainstSingleRbl() {
        RblResult result = RblChecker.checkIpAgainstRbl(LISTED_IP, "test-rbl-1.example.com");

        assertNotNull(result);
        assertEquals(LISTED_IP, result.getIp());
        assertEquals("test-rbl-1.example.com", result.getRblProvider());
        assertTrue(result.isListed());
        assertEquals(1, result.getResponseRecords().size());
        assertEquals("127.0.0.2", result.getResponseRecords().get(0));
    }

    /**
     * Test checking an invalid IP against a single RBL.
     */
    @Test
    void testCheckInvalidIpAgainstSingleRbl() {
        RblResult result = RblChecker.checkIpAgainstRbl(INVALID_IP, "test-rbl-1.example.com");

        assertNotNull(result);
        assertEquals(INVALID_IP, result.getIp());
        assertEquals("test-rbl-1.example.com", result.getRblProvider());
        assertFalse(result.isListed());
        assertTrue(result.getResponseRecords().isEmpty());
    }

    /**
     * Test checking an IP against multiple RBLs.
     */
    @Test
    void testCheckIpAgainstMultipleRbls() {
        List<String> rblProviders = Arrays.asList(
                "test-rbl-1.example.com",
                "test-rbl-2.example.com",
                "test-rbl-3.example.com"
        );

        List<RblResult> results = RblChecker.checkIpAgainstRbls(LISTED_IP, rblProviders);

        assertNotNull(results);
        assertEquals(3, results.size());

        // Check individual results
        RblResult result1 = findResultByProvider(results, "test-rbl-1.example.com");
        assertTrue(result1.isListed());
        assertEquals(1, result1.getResponseRecords().size());

        RblResult result2 = findResultByProvider(results, "test-rbl-2.example.com");
        assertTrue(result2.isListed());
        assertEquals(2, result2.getResponseRecords().size());

        RblResult result3 = findResultByProvider(results, "test-rbl-3.example.com");
        assertFalse(result3.isListed());
        assertTrue(result3.getResponseRecords().isEmpty());
    }

    /**
     * Test handling of empty or null input for multiple RBL check.
     */
    @Test
    void testCheckIpAgainstRblsWithInvalidInput() {
        // Test with null IP
        assertTrue(RblChecker.checkIpAgainstRbls(null, Arrays.asList("test-rbl-1.example.com")).isEmpty());

        // Test with empty IP
        assertTrue(RblChecker.checkIpAgainstRbls("", Arrays.asList("test-rbl-1.example.com")).isEmpty());

        // Test with null RBL list
        assertTrue(RblChecker.checkIpAgainstRbls(CLEAN_IP, null).isEmpty());

        // Test with empty RBL list
        assertTrue(RblChecker.checkIpAgainstRbls(CLEAN_IP, Arrays.asList()).isEmpty());
    }

    /**
     * Test timeout functionality.
     * This is hard to test properly without mocking the DNS lookups with delays,
     * but we can at least verify the method executes without exceptions.
     */
    @Test
    void testCheckIpAgainstRblsWithTimeout() {
        List<String> rblProviders = Arrays.asList(
                "test-rbl-1.example.com",
                "test-rbl-2.example.com"
        );

        List<RblResult> results = RblChecker.checkIpAgainstRbls(LISTED_IP, rblProviders, 1);

        assertNotNull(results);
        assertEquals(2, results.size());
    }

    @Test
    void errorCodesAndAnswersOutsideTheLoopbackRangeAreNoListing() {
        LocalDnsResolver.put("5.0.0.10.refusing.example.com", Type.A, List.of("127.255.255.254"));
        LocalDnsResolver.put("5.0.0.10.uribl.example.com", Type.A, List.of("127.0.0.1"));
        LocalDnsResolver.put("5.0.0.10.hijacked.example.com", Type.A, List.of("198.51.100.1"));
        LocalDnsResolver.put("5.0.0.10.mixed.example.com", Type.A, List.of("127.255.255.254", "127.0.0.2"));

        for (String provider : List.of("refusing.example.com", "uribl.example.com", "hijacked.example.com")) {
            RblResult result = RblChecker.checkIpAgainstRbl("10.0.0.5", provider);
            assertFalse(result.isListed(), provider);
            assertTrue(result.isFailed(), provider);
        }
        RblResult mixed = RblChecker.checkIpAgainstRbl("10.0.0.5", "mixed.example.com");
        assertTrue(mixed.isListed());
        assertFalse(mixed.isFailed());
        assertFalse(RblChecker.checkIpAgainstRbl(CLEAN_IP, "test-rbl-1.example.com").isFailed(), "Not listed is no failure");
    }

    @Test
    void aRefusedLookupIsNotRememberedAsClean() {
        LocalDnsResolver.put("9.0.0.10.later.example.com", Type.A, List.of("127.255.255.254"));
        List<RblResult> refused = RblChecker.checkIpAgainstRbls("10.0.0.9", List.of("later.example.com"));
        assertTrue(refused.get(0).isFailed());

        LocalDnsResolver.put("9.0.0.10.later.example.com", Type.A, List.of("127.0.0.2"));
        Lookup.getDefaultCache(DClass.IN).clearCache();
        assertTrue(RblChecker.checkIpAgainstRbls("10.0.0.9", List.of("later.example.com")).get(0).isListed(),
                "Asked again on the next connection");
    }

    @Test
    void aLookupTheResolverCannotAnswerFails() {
        Lookup.setDefaultResolver(new LocalDnsResolver() {
            @Override
            public Message send(Message question) {
                Message answer = super.send(question);
                answer.getHeader().setRcode(Rcode.SERVFAIL);
                return answer;
            }
        });
        try {
            Lookup.getDefaultCache(DClass.IN).clearCache();
            RblResult result = RblChecker.checkIpAgainstRbl("10.0.0.11", "test-rbl-1.example.com");
            assertFalse(result.isListed());
            assertTrue(result.isFailed(), "A SERVFAIL says nothing about the IP");
        } finally {
            Lookup.setDefaultResolver(new LocalDnsResolver());
        }
    }

    @Test
    void checksStillRunningWhenTheirConnectionGivesUpAreInterrupted() throws Exception {
        AtomicInteger finished = new AtomicInteger();
        Lookup.setDefaultResolver(new LocalDnsResolver() {
            @Override
            public Message send(Message question) {
                try {
                    Thread.sleep(1500);
                    finished.incrementAndGet();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return super.send(question);
            }
        });
        try {
            List<String> providers = new ArrayList<>();
            for (int i = 0; i < 30; i++) {
                providers.add("slow-" + i + ".example.com");
            }
            List<RblResult> results = RblChecker.checkIpAgainstRbls("10.0.0.12", providers, 1);
            assertTrue(results.stream().allMatch(RblResult::isFailed), "Timed out");
            Thread.sleep(2500);
            assertEquals(0, finished.get(), "No lookup outlives its connection's timeout");
        } finally {
            Lookup.setDefaultResolver(new LocalDnsResolver());
        }
    }

    @Test
    void ipv6ClientsAreLookedUpByTheirNibbles() {
        String reversed = "1.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.8.b.d.0.1.0.0.2";
        assertEquals(reversed, RblChecker.reverseIp("2001:db8::1"));
        assertEquals("1.0.0.10", RblChecker.reverseIp("::ffff:10.0.0.1"), "An IPv4-mapped address is its IPv4 address");
        assertTrue(RblChecker.isValidIp("2001:db8::1"));
        assertFalse(RblChecker.isValidIp("2001:db8::zz"));
        assertFalse(RblChecker.isValidIp("mail.example.com"));

        LocalDnsResolver.put(reversed + ".test-rbl-1.example.com", Type.A, List.of("127.0.0.2"));
        RblResult result = RblChecker.checkIpAgainstRbl("2001:db8::1", "test-rbl-1.example.com");
        assertTrue(result.isListed());
        assertFalse(result.isFailed());
    }

    /**
     * Helper method to find a result by RBL provider name.
     */
    private RblResult findResultByProvider(List<RblResult> results, String providerName) {
        return results.stream()
                .filter(r -> r.getRblProvider().equals(providerName))
                .findFirst()
                .orElse(null);
    }
}
