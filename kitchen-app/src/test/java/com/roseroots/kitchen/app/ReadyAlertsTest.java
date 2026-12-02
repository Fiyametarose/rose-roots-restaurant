package com.roseroots.kitchen.app;

import com.roseroots.kitchen.model.Ticket;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ReadyAlertsTest {
    @Test
    void seedsHistoricalOrdersAndAlertsOnceForEachPreviouslyObservedReadyTransition() {
        var tracker = new ReadyAlerts.ReadyTransitions();
        UUID previous = UUID.randomUUID(), first = UUID.randomUUID(), second = UUID.randomUUID();
        var alreadyReady = ticket(previous, Ticket.Status.READY, Ticket.Type.DINE_IN, "Table 01");
        var preparing = ticket(first, Ticket.Status.PREPARING, Ticket.Type.DINE_IN, "Table 01");
        var waiting = ticket(second, Ticket.Status.RECEIVED, Ticket.Type.TAKEAWAY, "P-042");
        assertTrue(tracker.observe(List.of(alreadyReady, preparing, waiting), null).isEmpty());
        assertTrue(tracker.observe(List.of(preparing), null).isEmpty());
        assertTrue(tracker.observe(List.of(), null).isEmpty());
        var readyOne = ticket(first, Ticket.Status.READY, Ticket.Type.DINE_IN, "Table 01");
        var readyTwo = ticket(second, Ticket.Status.READY, Ticket.Type.TAKEAWAY, "P-042");
        assertEquals(List.of(new ReadyAlerts.ReadyChange(readyOne, 1), new ReadyAlerts.ReadyChange(readyTwo, 1)), tracker.observe(List.of(alreadyReady, readyOne, readyTwo), null));
        assertTrue(tracker.observe(List.of(readyOne, readyTwo), null).isEmpty());
        tracker.reset();
        assertTrue(tracker.observe(List.of(readyOne, readyTwo), null).isEmpty());
    }

    @Test
    void usesCommittedEventTimeForOrdersThatBecameReadyBetweenReads() {
        var tracker = new ReadyAlerts.ReadyTransitions();
        var baseline = java.time.Instant.parse("2026-11-28T20:00:00Z");
        assertTrue(tracker.observe(List.of(), baseline).isEmpty());
        var ready = datedReady(baseline.plusSeconds(2));
        var historical = datedReady(baseline.minusSeconds(1));
        assertEquals(List.of(new ReadyAlerts.ReadyChange(ready, 1)), tracker.observe(List.of(ready, historical), baseline.plusSeconds(4)));
        assertTrue(tracker.observe(List.of(ready), baseline.plusSeconds(7)).isEmpty());
    }

    @Test
    void alertsForNewReadyPortionsButDoesNotReplayPortionsHandedOffOrReconnected() {
        var tracker = new ReadyAlerts.ReadyTransitions();
        var id = UUID.randomUUID();
        var baseline = portions(id, 0, 0);
        assertTrue(tracker.observe(List.of(baseline), null).isEmpty());
        var partial = portions(id, 3, 0);
        var first = tracker.observe(List.of(partial), null).getFirst();
        assertEquals(3, first.portions());
        assertTrue(first.message().contains("3 portions ready to serve."));
        assertTrue(tracker.observe(List.of(partial), null).isEmpty());
        assertTrue(tracker.observe(List.of(), null).isEmpty());
        assertTrue(tracker.observe(List.of(partial), null).isEmpty());
        assertTrue(tracker.observe(List.of(portions(id, 1, 2)), null).isEmpty());
        var next = tracker.observe(List.of(portions(id, 2, 2)), null).getFirst();
        assertEquals(1, next.portions());
        assertTrue(next.message().contains("1 portion ready to serve."));
        tracker.reset();
        assertTrue(tracker.observe(List.of(partial), null).isEmpty());
    }

    private static Ticket portions(UUID id, int ready, int handedOff) {
        var original = ticket(id, Ticket.Status.PREPARING, Ticket.Type.DINE_IN, "Table 01");
        var progress = new Ticket.QuantityProgress(7, 7 - ready - handedOff, ready, handedOff, 0, 7 - ready - handedOff);
        var item = new Ticket.Item(1, "Pilau", 7, Ticket.Station.HOT, "", "", "", "",
                Ticket.Status.PREPARING, new Ticket.ServerItem(id, 4, "NOT_REQUIRED", false, null, null, null, progress));
        return new Ticket(original.id(), original.type(), original.destination(), original.orderedAt(),
                original.delayTarget(), original.rushHistory(), List.of(item), null, original.server());
    }

    @Test
    void actionableArrivalsSeedBacklogAndDoNotRepeatAfterReconnectOrStateChanges() {
        var tracker = new ReadyAlerts.Arrivals();
        var baseline = java.time.Instant.parse("2026-11-28T20:00:00Z");
        var backlog = new ReadyAlerts.Arrival("already-assigned", baseline.minusSeconds(30), "Existing request");
        var held = new ReadyAlerts.Arrival("held-line", null, null);
        assertTrue(tracker.observe(List.of(backlog, held), baseline).isEmpty());
        var newLineOnExistingOrder = new ReadyAlerts.Arrival("added-line", null, "New preparation");
        var escalation = new ReadyAlerts.Arrival("request/3", baseline.plusSeconds(3), "Escalation");
        var hiddenBacklog = new ReadyAlerts.Arrival("old-cash", baseline.minusSeconds(1), "Existing cash");
        var cleared = new ReadyAlerts.Arrival("held-line", null, "Now cleared");
        assertEquals(List.of(newLineOnExistingOrder, escalation), tracker.observe(
                List.of(newLineOnExistingOrder, escalation, hiddenBacklog, cleared), baseline.plusSeconds(5)));
        assertTrue(tracker.observe(List.of(), baseline.plusSeconds(6)).isEmpty());
        assertTrue(tracker.observe(List.of(newLineOnExistingOrder, escalation, backlog), baseline.plusSeconds(8)).isEmpty());
        tracker.reset();
        assertTrue(tracker.observe(List.of(escalation), baseline.plusSeconds(9)).isEmpty());
    }

    @Test
    void viewingInboxClearsUnreadWithoutRunningAnyWorkspaceOrTaskAction() {
        var inbox = new ReadyAlerts.Inbox();
        Runnable action = () -> fail("Opening the inbox must not take action");
        inbox.add(new ReadyAlerts.Entry("New preparation", action));
        inbox.add(new ReadyAlerts.Entry("Cash pending", action));
        assertEquals(2, inbox.unread());
        inbox.read();
        assertEquals(0, inbox.unread());
        assertEquals(2, inbox.entries().size());
        inbox.add(new ReadyAlerts.Entry("Supervisor escalation", action));
        assertEquals(1, inbox.unread());
        inbox.reset();
        assertTrue(inbox.entries().isEmpty());
        assertEquals(0, inbox.unread());
    }

    private static Ticket datedReady(java.time.Instant at) {
        var original = ticket(UUID.randomUUID(), Ticket.Status.READY, Ticket.Type.DINE_IN, "Table 01");
        var server = original.server();
        return new Ticket(original.id(), original.type(), original.destination(), original.orderedAt(),
                original.delayTarget(), original.rushHistory(), original.items(), original.completion(),
                new Ticket.ServerOrder(server.id(), server.sessionId(), server.version(), server.status(),
                        false, false, "", null, "#8", at));
    }

    @Test
    void speechOnlyUsesValidatedOperationalIdentifiers() {
        var id = UUID.randomUUID();
        assertEquals("Order number 8, Table 01, ready for service.",
                ReadyAlerts.announcement(ticket(id, Ticket.Status.READY, Ticket.Type.DINE_IN, "Table 01")));
        assertEquals("Takeaway pickup P 0 4 2, ready for collection.",
                ReadyAlerts.announcement(ticket(id, Ticket.Status.READY, Ticket.Type.TAKEAWAY, "P-042")));
        assertEquals("An order is ready. Check the service queue.",
                ReadyAlerts.announcement(ticket(id, Ticket.Status.READY, Ticket.Type.DINE_IN, "Table Private text")));
    }

    private static Ticket ticket(UUID id, Ticket.Status status, Ticket.Type mode, String destination) {
        return new Ticket(8, mode, destination, OffsetDateTime.parse("2026-11-28T20:00:00Z"),
                null, List.of(), List.of(new Ticket.Item(1, "Tea", 1, Ticket.Station.HOT, "", "", "", "", status)),
                null, new Ticket.ServerOrder(id, id, 4, status, false, false, "", null, "#8"));
    }
}
