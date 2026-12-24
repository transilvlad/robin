package com.mimecast.robin.scanners.rbl;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BlocklistAnswerTest {

    @Test
    void onlyAddressesInLoopbackRangeThatAreNotErrorCodesAreListings() {
        for (String listing : List.of("127.0.0.2", "127.0.0.4", "127.0.0.10", "127.0.1.2", "127.0.0.255")) {
            assertTrue(BlocklistAnswer.isListing(listing), listing);
        }
        for (String error : List.of("127.255.255.252", "127.255.255.254", "127.255.255.255", "127.0.0.1",
                "127.0.1.255", "127.0.2.255",
                "198.51.100.1", "10.0.0.2", "::1", "127.0.0", "")) {
            assertFalse(BlocklistAnswer.isListing(error), error);
        }
    }

    @Test
    void anErrorCodeFailsTheLookupUnlessAnotherAnswerLists() {
        BlocklistAnswer refused = BlocklistAnswer.read("2.0.0.10.zen.example", "zen.example", List.of("127.255.255.254"));
        assertFalse(refused.listed());
        assertTrue(refused.failed());

        BlocklistAnswer mixed = BlocklistAnswer.read("2.0.0.10.zen.example", "zen.example",
                List.of("127.255.255.254", "127.0.0.2"));
        assertTrue(mixed.listed());
        assertFalse(mixed.failed());

        BlocklistAnswer none = BlocklistAnswer.read("2.0.0.10.zen.example", "zen.example", List.of());
        assertFalse(none.listed());
        assertFalse(none.failed());
    }
}
