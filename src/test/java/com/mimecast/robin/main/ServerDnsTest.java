package com.mimecast.robin.main;

import com.mimecast.robin.config.server.DnsConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.xbill.DNS.Cache;
import org.xbill.DNS.DClass;
import org.xbill.DNS.Lookup;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;

/**
 * The dns configuration's cache settings apply to the cache lookups use.
 */
@Isolated // Replaces the default DNS cache.
class ServerDnsTest {
    private Cache before;

    @BeforeEach
    void saveCache() {
        before = Lookup.getDefaultCache(DClass.IN);
    }

    @AfterEach
    void restoreCache() {
        Lookup.setDefaultCache(before, DClass.IN);
    }

    @Test
    void aDisabledCacheIsTheOneLookupsUse() {
        Server.configureDns(new DnsConfig(Map.of("cacheEnabled", false)));

        Cache cache = Lookup.getDefaultCache(DClass.IN);
        assertNotSame(before, cache);
        assertEquals(0, cache.getMaxEntries());
        assertEquals(0, cache.getMaxNCache());
    }

    @Test
    void cacheLimitsApplyToTheCacheLookupsUse() {
        Lookup.setDefaultCache(new Cache(DClass.IN), DClass.IN);
        Server.configureDns(new DnsConfig(Map.of("cacheMaxEntries", 1234, "cacheMaxNegativeSeconds", 60)));

        Cache cache = Lookup.getDefaultCache(DClass.IN);
        assertEquals(1234, cache.getMaxEntries());
        assertEquals(60, cache.getMaxNCache());
    }

    @Test
    void theFormerNameOfTheNegativeLimitIsStillRead() {
        assertEquals(30, new DnsConfig(Map.of("cacheMaxNegativeEntries", 30)).getCacheMaxNegativeSeconds());
        assertEquals(60, new DnsConfig(Map.of("cacheMaxNegativeEntries", 30, "cacheMaxNegativeSeconds", 60))
                .getCacheMaxNegativeSeconds());
        assertEquals(0, new DnsConfig(null).getCacheMaxNegativeSeconds());
    }
}
