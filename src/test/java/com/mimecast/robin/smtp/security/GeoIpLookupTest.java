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
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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

    @Test
    void aDatabaseThatHoldsNoCountriesAnswersNone(@TempDir(cleanup = CleanupMode.NEVER) Path directory) throws IOException {
        // The reader keeps the file mapped, so it is left for the system to remove.
        Path database = directory.resolve("GeoLite2-ASN.mmdb");
        Files.write(database, asnDatabase());

        assertNull(GeoIpLookup.getCountryCode("192.0.2.1", database.toString()));
    }

    /**
     * Builds a MaxMind database of the type GeoLite2-ASN that holds no records, only its metadata.
     */
    private static byte[] asnDatabase() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(new byte[]{(byte) 0xAB, (byte) 0xCD, (byte) 0xEF});
        out.writeBytes("MaxMind.com".getBytes(StandardCharsets.US_ASCII));
        out.write(0xE9); // A map of nine entries.
        text(out, "binary_format_major_version");
        out.writeBytes(new byte[]{(byte) 0xA1, 2});
        text(out, "binary_format_minor_version");
        out.write(0xA0);
        text(out, "build_epoch");
        out.writeBytes(new byte[]{4, 2, 0x60, 0, 0, 0});
        text(out, "database_type");
        text(out, "GeoLite2-ASN");
        text(out, "description");
        out.write(0xE0);
        text(out, "ip_version");
        out.writeBytes(new byte[]{(byte) 0xA1, 4});
        text(out, "languages");
        out.writeBytes(new byte[]{0, 4});
        text(out, "node_count");
        out.write(0xC0);
        text(out, "record_size");
        out.writeBytes(new byte[]{(byte) 0xA1, 24});
        return out.toByteArray();
    }

    private static void text(ByteArrayOutputStream out, String text) {
        out.write(0x40 | text.length());
        out.writeBytes(text.getBytes(StandardCharsets.US_ASCII));
    }
}
