package com.roseroots.customer.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

class TakeawayDisplayTest {
    @Test
    void readsEmptyAndActiveSnapshots() {
        assertEquals(new TakeawayDisplay.Snapshot(List.of(), List.of(), List.of()),
                TakeawayDisplay.Snapshot.read("{\"submitted\":[],\"preparing\":[],\"ready\":[]}"));
        assertEquals(new TakeawayDisplay.Snapshot(List.of(), List.of("P-001"), List.of("P-002")),
                TakeawayDisplay.Snapshot.read("{\"submitted\":[],\"preparing\":[\"P-001\"],\"ready\":[\"P-002\"]}"));
    }

    @Test
    void rejectsDuplicateReferencesAndNonPublicPayloads() {
        assertThrows(IllegalArgumentException.class,
                () -> TakeawayDisplay.Snapshot.read("{\"submitted\":[],\"preparing\":[\"P-001\"],\"ready\":[\"P-001\"]}"));
        assertThrows(IllegalArgumentException.class,
                () -> TakeawayDisplay.Snapshot.read("{\"submitted\":[],\"preparing\":[],\"ready\":[],\"pin\":\"private\"}"));
        assertThrows(IllegalArgumentException.class,
                () -> TakeawayDisplay.Snapshot.read("{\"submitted\":[],\"preparing\":[\"internal-order-id\"],\"ready\":[]}"));
    }
}
