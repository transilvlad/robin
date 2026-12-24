package com.mimecast.robin.mx.client;

import com.mimecast.robin.mx.MailRoutingException;
import com.mimecast.robin.mx.util.LocalDnsResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.xbill.DNS.*;

import java.net.InetAddress;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
class DeliveryDnsResolutionTest {
    private Resolver previous;
    private Cache previousCache;
    private List<Name> previousSearchPath;

    @BeforeEach
    void setUp() {
        previous = Lookup.getDefaultResolver();
        previousCache = Lookup.getDefaultCache(DClass.IN);
        previousSearchPath = Lookup.getDefaultSearchPath();
        Lookup.setDefaultResolver(new DeliveryResolver());
    }

    @AfterEach
    void restore() {
        Lookup.setDefaultResolver(previous);
        Lookup.setDefaultCache(previousCache, DClass.IN);
        Lookup.setDefaultSearchPath(previousSearchPath);
    }

    @Test
    void deliveryLookupsUseTheCacheTheDnsConfigurationSets() throws TextParseException {
        Cache cache = new Cache(DClass.IN);
        Lookup.setDefaultCache(cache, DClass.IN);

        new XBillDnsRecordClient().getDeliveryMxRecords("delivery-cache.test.");

        assertTrue(cache.lookupRecords(Name.fromString("delivery-cache.test."), Type.A, Credibility.NORMAL)
                .isSuccessful());
    }

    @Test
    void nullMxNeverFallsBackToAnAddress() {
        MailRoutingException failure = assertThrows(MailRoutingException.class,
                () -> new XBillDnsRecordClient().getDeliveryMxRecords("delivery-nullmx.test."));
        assertTrue(failure.isPermanent());
        assertTrue(failure.getMessage().contains("Null MX"));
    }

    @Test
    void nxdomainIsPermanent() {
        MailRoutingException failure = assertThrows(MailRoutingException.class,
                () -> new XBillDnsRecordClient().getDeliveryMxRecords("delivery-nxdomain.test."));
        assertTrue(failure.isPermanent());
    }

    @Test
    void aDomainThatDoesNotExistIsNotLookedUpUnderTheSearchDomainsOfTheHost() throws TextParseException {
        // As resolv.conf's "search" sets; a wildcard there would take the mail of every mistyped domain.
        Lookup.setDefaultSearchPath("search.test");
        Lookup.setDefaultCache(new Cache(DClass.IN), DClass.IN);

        MailRoutingException failure = assertThrows(MailRoutingException.class,
                () -> new XBillDnsRecordClient().getDeliveryMxRecords("delivery-missing.test"));

        assertTrue(failure.isPermanent());
    }

    @Test
    void servfailNeverFallsBackToAnAddress() {
        MailRoutingException failure = assertThrows(MailRoutingException.class,
                () -> new XBillDnsRecordClient().getDeliveryMxRecords("delivery-servfail.test."));
        assertFalse(failure.isPermanent());
    }

    @Test
    void noMxWithAnAddressUsesImplicitMx() {
        var records = new XBillDnsRecordClient().getDeliveryMxRecords("delivery-fallback.test.");
        assertEquals(1, records.size());
        assertEquals("delivery-fallback.test.", records.getFirst().getValue());
    }

    private static class DeliveryResolver extends LocalDnsResolver {
        @Override
        public Message send(Message query) {
            Message response = new Message(query.getHeader().getID());
            response.getHeader().setFlag(Flags.QR);
            response.getHeader().setFlag(Flags.AA);
            var question = query.getQuestion();
            response.addRecord(question, Section.QUESTION);
            String name = question.getName().toString();
            try {
                if (name.contains("nxdomain") || name.equals("delivery-missing.test.")) {
                    response.getHeader().setRcode(Rcode.NXDOMAIN);
                } else if (question.getType() == Type.MX && name.contains("servfail")) {
                    response.getHeader().setRcode(Rcode.SERVFAIL);
                } else if (question.getType() == Type.MX && name.contains("nullmx")) {
                    response.addRecord(new MXRecord(question.getName(), DClass.IN, 60, 0, Name.root), Section.ANSWER);
                } else if (question.getType() == Type.A) {
                    response.addRecord(new ARecord(question.getName(), DClass.IN, 60,
                            InetAddress.getByName("192.0.2.1")), Section.ANSWER);
                }
            } catch (java.net.UnknownHostException e) {
                throw new AssertionError(e);
            }
            return response;
        }

        @Override
        public CompletionStage<Message> sendAsync(Message query) {
            return CompletableFuture.completedFuture(send(query));
        }

        @Override
        public CompletionStage<Message> sendAsync(Message query, Executor executor) {
            return sendAsync(query);
        }
    }
}
