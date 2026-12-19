package com.mimecast.robin.smtp.security;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for GeoIpLookup.
 */
@Isolated
class GeoIpLookupTest {

    @BeforeEach
    void setUp() {
        GeoIpLookup.setReader(null);
    }

    @AfterEach
    void tearDown() {
        GeoIpLookup.setReader(null);
    }

    @Test
    void missingDatabaseIsNotReloadedOnEveryLookup() {
        Logger logger = (Logger) LogManager.getLogger(GeoIpLookup.class);
        List<String> errors = new ArrayList<>();
        AbstractAppender appender = new AbstractAppender("geoip-lookup-test", null, null,
                true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                if (event.getLevel() == Level.ERROR) {
                    errors.add(event.getMessage().getFormattedMessage());
                }
            }
        };
        Level previousLevel = logger.getLevel();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.INFO);
        try {
            for (int i = 0; i < 10; i++) {
                assertNull(GeoIpLookup.getCountryCode("192.0.2.1", "/nonexistent/GeoLite2-Country.mmdb"));
            }
            assertEquals(1, errors.size());

            // A different path is tried straight away.
            assertNull(GeoIpLookup.getCountryCode("192.0.2.1", "/nonexistent/Other.mmdb"));
            assertEquals(2, errors.size());
        } finally {
            logger.removeAppender(appender);
            logger.setLevel(previousLevel);
            appender.stop();
        }
    }
}
