package com.roseroots.kitchen.components;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

public final class OperationsTime {
    private static final DateTimeFormatter DISPLAY =
            DateTimeFormatter.ofPattern("MMM d, yyyy HH:mm:ss z", Locale.ENGLISH);

    private OperationsTime() {}

    public static String local(String utc) {
        return format(Instant.parse(utc), ZoneId.systemDefault());
    }

    static String format(Instant instant, ZoneId zone) {
        return DISPLAY.withZone(zone).format(instant);
    }

    public static String elapsed(Instant accepted, Instant asOf) {
        long seconds = Math.max(0, Duration.between(accepted, asOf).toSeconds());
        return String.format(Locale.ROOT, "%dh %02dm %02ds", seconds / 3600, seconds / 60 % 60, seconds % 60);
    }
}
