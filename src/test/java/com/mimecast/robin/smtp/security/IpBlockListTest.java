package com.mimecast.robin.smtp.security;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for IpBlockList.
 */
@Isolated
class IpBlockListTest {

    @Test
    void hostNameEntriesAreNotResolved() {
        IpBlockList list = new IpBlockList("test");

        // A host name would need a DNS lookup on the accept thread, so it never matches.
        assertNull(list.match("127.0.0.1", List.of("localhost")));
        assertEquals("127.0.0.0/8", list.match("127.0.0.1", List.of("localhost", "127.0.0.0/8")));
    }

    @Test
    void invalidEntriesWarnOncePerConfiguration() {
        Logger logger = (Logger) LogManager.getLogger(IpBlockList.class);
        List<String> warnings = new ArrayList<>();
        AbstractAppender appender = new AbstractAppender("ip-block-list-test", null, null,
                true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                if (event.getLevel() == Level.WARN) {
                    warnings.add(event.getMessage().getFormattedMessage());
                }
            }
        };
        Level previousLevel = logger.getLevel();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.WARN);
        try {
            IpBlockList list = new IpBlockList("test");
            List<String> entries = List.of("bad..entry", "10.0.0.0/99", "10.0.0.0/8");
            for (int i = 0; i < 5; i++) {
                assertEquals("10.0.0.0/8", list.match("10.1.2.3", entries));
            }
            assertEquals(2, warnings.size());

            // A reloaded configuration is parsed again.
            assertNull(list.match("10.1.2.3", List.of("bad..entry")));
            assertEquals(3, warnings.size());
        } finally {
            logger.removeAppender(appender);
            logger.setLevel(previousLevel);
            appender.stop();
        }
    }

    @Test
    void ipv4MappedClientsMatchIpv4Entries() {
        IpBlockList list = new IpBlockList("test");

        assertEquals("192.0.2.0/24", list.match("::ffff:192.0.2.7", List.of("192.0.2.0/24")));
    }
}
