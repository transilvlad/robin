package com.mimecast.robin.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class NodeIdentityTest {

    @Test
    void aFeaturesOwnNameWinsOverTheEnvironment() {
        assertEquals("mta-1", NodeIdentity.choose(" mta-1 ", "mta-9"));
    }

    @Test
    void aFeatureWithoutANameTakesTheEnvironments() {
        assertEquals("mta-2", NodeIdentity.choose("", " mta-2 "));
        assertEquals("mta-2", NodeIdentity.choose(null, "mta-2"));
        assertEquals("mta-2", NodeIdentity.choose("  ", "mta-2"));
    }

    @Test
    void neitherNameLeavesItEmpty() {
        assertEquals("", NodeIdentity.choose("", null));
        assertEquals("", NodeIdentity.choose(null, " "));
    }
}
