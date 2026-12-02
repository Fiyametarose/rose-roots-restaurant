package com.roseroots.kitchen.service.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.gson.JsonNull;
import com.roseroots.kitchen.model.OrderCompletion;
import com.roseroots.kitchen.model.Ticket;
import java.time.OffsetDateTime;
import org.junit.jupiter.api.Test;

class KitchenTicketJsonTest {
    private final KitchenTicketJson parser = new KitchenTicketJson(id -> 1);

    @Test
    void preparingTicketWithPartialHandoffAndNullCompletionStaysActive() {
        var response = KitchenHttpFixture.ticket("PREPARING", 4, false);
        response.add("completedAt", JsonNull.INSTANCE);
        response.getAsJsonObject("order").getAsJsonArray("lines").get(0).getAsJsonObject()
                .add("quantityProgress", KitchenTicketJson.object("""
                {"allocated":1,"preparing":1,"ready":0,"handedOff":1,"available":0,"outstanding":1}
                """));

        var ticket = parser.ticket(response);

        assertNull(ticket.completion());
        assertEquals(Ticket.Status.PREPARING, ticket.status());
        assertEquals(1, ticket.handedOffQuantity());
        assertEquals(4, ticket.server().version());
    }

    @Test
    void dineInPackingPreferenceSurvivesReadyAndRejectsImpossibleQuantities() {
        var response = KitchenHttpFixture.ticket("READY", 4, false);
        var order = response.getAsJsonObject("order");
        var pricing = order.getAsJsonArray("lines").get(0).getAsJsonObject().getAsJsonObject("pricing");
        pricing.addProperty("packagedQuantity", 1);
        var ticket = parser.ticket(response);
        assertEquals(1, ticket.items().getFirst().packagedQuantity());
        assertEquals(2, ticket.readyQuantity());
        pricing.addProperty("packagedQuantity", 3);
        assertThrows(IllegalArgumentException.class, () -> parser.ticket(response));
    }

    @Test
    void completedTicketRetainsItsHandoffTimestamp() {
        var response = KitchenHttpFixture.ticket("SERVED", 5, false);
        var completedAt = OffsetDateTime.parse("2026-11-20T18:12:00Z");
        response.addProperty("completedAt", completedAt.toString());

        assertEquals(new OrderCompletion(OrderCompletion.Status.SERVED, completedAt),
                parser.ticket(response).completion());
    }

    @Test
    void preparingTicketRejectsAnUnexpectedCompletionTimestamp() {
        var response = KitchenHttpFixture.ticket("PREPARING", 4, false);
        response.addProperty("completedAt", "2026-11-20T18:12:00Z");

        assertThrows(IllegalArgumentException.class, () -> parser.ticket(response));
    }
}