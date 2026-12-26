package com.mimecast.robin.config.store;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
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
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A server's override applies only keys its base configuration has, and says which it ignores.
 */
@Isolated
class ConfigStoreOverrideTest {

    @Test
    void anOverrideReplacesTheKeysTheBaseHas() {
        List<String> warnings = new ArrayList<>();
        JsonElement merged = warningsLogged(warnings, () -> ConfigStoreSyncManager.applyOverride("robin2", "queue.json5",
                json("{nodeId: '', workerThreads: 8, retry: {totalRetries: 168, firstWaitMinutes: 5}}"),
                json("{nodeId: 'mta-2', retry: {firstWaitMinutes: 1}}"), new ArrayList<>()));

        assertEquals(json("{nodeId: 'mta-2', workerThreads: 8, retry: {totalRetries: 168, firstWaitMinutes: 1}}"), merged);
        assertTrue(warnings.isEmpty(), warnings.toString());
    }

    @Test
    void anOverrideKeyTheBaseLacksIsIgnoredWithAWarning() {
        List<String> warnings = new ArrayList<>();
        List<String> ignored = new ArrayList<>();
        JsonElement merged = warningsLogged(warnings, () -> ConfigStoreSyncManager.applyOverride("robin2", "queue.json5",
                json("{workerThreads: 8, retry: {totalRetries: 168}}"),
                json("{nodeId: 'mta-2', workerThreads: 4, retry: {maxAgeSeconds: 60}}"), ignored));

        assertEquals(List.of("nodeId", "retry.maxAgeSeconds"), ignored);
        assertEquals(json("{workerThreads: 4, retry: {totalRetries: 168}}"), merged);
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("serverId=robin2, file=queue.json5, keys=nodeId, retry.maxAgeSeconds"),
                warnings.getFirst());
    }

    private static JsonElement json(String json) {
        return JsonParser.parseString(json);
    }

    private static <T> T warningsLogged(List<String> warnings, Supplier<T> action) {
        Logger logger = (Logger) LogManager.getLogger(ConfigStoreSyncManager.class);
        AbstractAppender appender = new AbstractAppender("config-store-override-test", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                if (event.getLevel().isMoreSpecificThan(Level.WARN)) {
                    warnings.add(event.getMessage().getFormattedMessage());
                }
            }
        };
        Level previousLevel = logger.getLevel();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.WARN);
        try {
            return action.get();
        } finally {
            logger.removeAppender(appender);
            logger.setLevel(previousLevel);
            appender.stop();
        }
    }
}
