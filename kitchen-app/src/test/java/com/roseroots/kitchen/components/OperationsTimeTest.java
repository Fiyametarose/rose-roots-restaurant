package com.roseroots.kitchen.components;

import java.time.Instant;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class OperationsTimeTest {
    @Test void displayAccountsForLocalDaylightSavingWithoutChangingElapsedTime() {
        Instant before = Instant.parse("2026-11-01T07:30:00Z");
        Instant after = Instant.parse("2026-11-01T08:30:00Z");
        ZoneId denver = ZoneId.of("America/Denver");
        assertEquals("Nov 1, 2026 01:30:00 MDT", OperationsTime.format(before, denver));
        assertEquals("Nov 1, 2026 01:30:00 MST", OperationsTime.format(after, denver));
        assertEquals("1h 00m 00s", OperationsTime.elapsed(before, after));
        assertEquals("0h 00m 00s", OperationsTime.elapsed(after, before));
    }
}
