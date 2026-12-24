package com.mimecast.robin.endpoints;

import com.mimecast.robin.smtp.security.FailureCounter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class LoginThrottleTest {
    private final AtomicLong now = new AtomicLong();
    private final LoginThrottle throttle = new LoginThrottle(new LoginThrottle.Settings(true, 900, 3, 2, 500, 5000),
            new FailureCounter("test:", now::get, 100, () -> null),
            new FailureCounter("test-accounts:", now::get, 100, () -> null));

    @Test
    void anAccountAloneIsNeverRefusedButItsFailedAnswersSlowDown() {
        for (int i = 0; i < 20; i++) {
            throttle.failed("Tony@example.com", "");
        }

        assertFalse(throttle.refused("tony@example.com", ""));
        assertFalse(throttle.refused("tony@example.com", "192.0.2.1"));
        assertEquals(5000, throttle.delayMillis("tony@example.com"));
        assertEquals(0, throttle.delayMillis("pepper@example.com"));
    }

    @Test
    void aPairAndThenAClientAreRefusedUntilTheWindowPasses() {
        throttle.failed("tony@example.com", "192.0.2.1");
        throttle.failed("tony@example.com", "192.0.2.1");
        assertTrue(throttle.refused("tony@example.com", "192.0.2.1"));
        assertFalse(throttle.refused("pepper@example.com", "192.0.2.1"));
        assertEquals(500, throttle.delayMillis("tony@example.com"));

        throttle.failed("pepper@example.com", "192.0.2.1");
        assertTrue(throttle.clientRefused("192.0.2.1"));
        assertFalse(throttle.clientRefused("192.0.2.2"));

        now.addAndGet(TimeUnit.SECONDS.toNanos(900));
        assertFalse(throttle.refused("tony@example.com", "192.0.2.1"));
    }

    @Test
    void aClientIsStillCountedWhenThereIsNoRoomToCountAnotherAccount() {
        LoginThrottle full = new LoginThrottle(new LoginThrottle.Settings(true, 900, 3, 2, 500, 5000),
                new FailureCounter("full:", now::get, 4, () -> null),
                new FailureCounter("full-accounts:", now::get, 2, () -> null));
        full.failed("tony@example.com", "192.0.2.1");
        full.failed("pepper@example.com", "");

        full.failed("happy@example.com", "192.0.2.1");
        full.failed("peter@example.com", "192.0.2.1");

        assertTrue(full.clientRefused("192.0.2.1"));
    }

    @Test
    void accountsFailingWithoutAClientAddressLeaveRoomToCountClients() {
        LoginThrottle full = new LoginThrottle(new LoginThrottle.Settings(true, 900, 3, 2, 500, 5000),
                new FailureCounter("full:", now::get, 4, () -> null),
                new FailureCounter("full-accounts:", now::get, 4, () -> null));
        for (String account : List.of("tony", "pepper", "happy", "peter")) {
            full.failed(account + "@example.com", "");
        }

        for (int i = 0; i < 3; i++) {
            full.failed("tony@example.com", "192.0.2.1");
        }

        assertTrue(full.clientRefused("192.0.2.1"));
    }

    @Test
    void anAccountNameIsCountedByNoMoreThanAnAddressCanHold() {
        throttle.failed("a".repeat(400) + "x", "");
        throttle.failed("a".repeat(400) + "x", "");

        assertEquals(500, throttle.delayMillis("a".repeat(400) + "y"), "A name is not kept past 320 characters");
    }

    @ParameterizedTest
    @ValueSource(strings = {"172.18.0.7", "10.1.2.3", "192.168.1.9", "127.0.0.1", "::1", "fd00::7"})
    void aLocalAddressManyUsersShareIsRefusedOnlyForTheAccountsThatFailedThere(String webmail) {
        // Webmail and a proxy in front of Robin's log every user in from one address.
        for (int i = 0; i < 20; i++) {
            throttle.failed("user" + i + "@example.com", webmail);
        }
        throttle.failed("tony@example.com", webmail);
        throttle.failed("tony@example.com", webmail);

        assertFalse(throttle.clientRefused(webmail));
        assertFalse(throttle.refused("pepper@example.com", webmail));
        assertTrue(throttle.refused("tony@example.com", webmail));
    }

    @Test
    void aDisabledThrottleCountsNothing() {
        LoginThrottle off = new LoginThrottle(new LoginThrottle.Settings(false, 900, 1, 1, 500, 5000),
                new FailureCounter("off:", now::get, 100, () -> null),
                new FailureCounter("off-accounts:", now::get, 100, () -> null));
        off.failed("tony@example.com", "192.0.2.1");

        assertFalse(off.refused("tony@example.com", "192.0.2.1"));
        assertEquals(0, off.delayMillis("tony@example.com"));
    }
}
