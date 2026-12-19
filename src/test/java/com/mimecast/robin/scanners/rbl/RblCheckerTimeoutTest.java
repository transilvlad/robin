package com.mimecast.robin.scanners.rbl;

import com.mimecast.robin.mx.util.LocalDnsResolver;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.xbill.DNS.Lookup;
import org.xbill.DNS.Message;
import org.xbill.DNS.Resolver;
import org.xbill.DNS.Type;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RBL checks against providers that do not answer.
 */
@Isolated
class RblCheckerTimeoutTest {

    private static Resolver previous;

    @BeforeAll
    static void before() {
        previous = Lookup.getDefaultResolver();

        // Queries to "hung" zones block until interrupted, like an unresponsive DNS server.
        Lookup.setDefaultResolver(new LocalDnsResolver() {
            @Override
            public Message send(Message question) {
                if (question.getQuestion().getName().toString().contains(".hung")) {
                    try {
                        Thread.sleep(Duration.ofSeconds(30));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("Lookup interrupted", e);
                    }
                }
                return super.send(question);
            }
        });
        LocalDnsResolver.put("2.0.0.10.listed.timeout-test.example.com", Type.A, List.of("127.0.0.2"));
        LocalDnsResolver.put("3.0.0.10.listed.timeout-test.example.com", Type.A, List.of("127.0.0.2"));
    }

    @AfterAll
    static void after() {
        Lookup.setDefaultResolver(previous);
    }

    @Test
    void slowProviderDoesNotDiscardListingFromAnother() {
        List<RblResult> results = RblChecker.checkIpAgainstRbls("10.0.0.2",
                List.of("listed.timeout-test.example.com", "a.hung.timeout-test.example.com"), 1);

        assertEquals(2, results.size());
        assertEquals("listed.timeout-test.example.com", results.get(0).getRblProvider());
        assertTrue(results.get(0).isListed());
        assertEquals("a.hung.timeout-test.example.com", results.get(1).getRblProvider());
        assertTrue(results.get(1).isFailed());
    }

    @Test
    void hungLookupsDoNotStarveLaterChecks() {
        // More hung providers than the checker could ever have had threads.
        List<String> hung = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            hung.add("p" + i + ".hung.timeout-test.example.com");
        }
        assertTrue(RblChecker.checkIpAgainstRbls("10.0.0.4", hung, 1).stream().noneMatch(RblResult::isListed));

        List<RblResult> results = assertTimeoutPreemptively(Duration.ofSeconds(5), () ->
                RblChecker.checkIpAgainstRbls("10.0.0.3", List.of("listed.timeout-test.example.com"), 2));
        assertEquals(1, results.size());
        assertTrue(results.getFirst().isListed());
    }
}
