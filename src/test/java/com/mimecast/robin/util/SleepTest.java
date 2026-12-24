package com.mimecast.robin.util;

import com.mimecast.robin.smtp.connection.LogCapture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Isolated
class SleepTest {

    @Test
    void aNapIsNotLoggedAtTheLevelsServersRunAt() {
        try (LogCapture logs = new LogCapture(Sleep.class)) {
            Sleep.nap(1);

            assertEquals("", logs.getLog());
        }
    }
}
