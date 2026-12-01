package com.roseroots.kitchen.service.http;

import com.google.gson.JsonObject;
import java.time.Instant;
import java.util.UUID;

public record ConnectedAssistanceRequest(UUID id, UUID sessionId, String destination, Type type, String note,
                                         State status, long version, Instant updatedAt, UUID ownerStaffId,
                                         Instant submittedAt, String orderNumber, String orderStatus,
                                         Instant orderAcceptedAt, boolean rush, boolean delayed, java.util.List<Event> events) {
    public record Event(String action, String message, Instant at, long version) {}
    public enum Type {
        WAITER("Call waiter"), DRINKING_WATER("Drinking water"), CUTLERY("Cutlery"), NAPKINS("Napkins"),
        ORDER_HELP("Order help"), BILL("Bill help"), OTHER("Other assistance"),
        ORDER_ENQUIRY("Order enquiry"), ORDER_DELAY("Order delay");
        public final String label;
        Type(String label) { this.label = label; }
    }

    public enum State {
        SUBMITTED("Submitted", "Acknowledge"), ACKNOWLEDGED("Acknowledged", "Start"),
        IN_PROGRESS("In progress", "Complete"), COMPLETED("Completed", ""), ESCALATED("Escalated", "");
        public final String label;
        public final String action;
        State(String label, String action) { this.label = label; this.action = action; }
        State next() { return values()[ordinal() + 1]; }
    }

    static ConnectedAssistanceRequest parse(JsonObject object) {
        UUID id = canonical(object.get("id").getAsString());
        UUID session = canonical(object.get("sessionId").getAsString());
        State status = State.valueOf(object.get("status").getAsString());
        long version = object.getAsJsonPrimitive("version").getAsBigDecimal().longValueExact();
        if (version < 1) throw new IllegalArgumentException("Invalid assistance version");
        boolean concern = object.has("orderNumber");
        var events = new java.util.ArrayList<Event>();
        if (concern) object.getAsJsonArray("events").forEach(value -> {
            var event = value.getAsJsonObject();
            events.add(new Event(event.get("action").getAsString(), event.get("message").isJsonNull()
                    ? "" : event.get("message").getAsString(), Instant.parse(event.get("at").getAsString()),
                    event.has("version") ? event.get("version").getAsLong() : 0));
        });
        return new ConnectedAssistanceRequest(id, session, object.get("serviceDestination").getAsString(),
                Type.valueOf(object.get("type").getAsString()), object.get("note").getAsString(), status, version,
                Instant.parse(object.get("updatedAt").getAsString()),
                object.has("ownerStaffId") && !object.get("ownerStaffId").isJsonNull() ? canonical(object.get("ownerStaffId").getAsString()) : null,
                Instant.parse(object.get("submittedAt").getAsString()), concern ? object.get("orderNumber").getAsString() : "",
                concern ? object.get("orderStatus").getAsString() : "",
                concern ? Instant.parse(object.get("orderAcceptedAt").getAsString()) : null,
                concern && object.get("orderRush").getAsBoolean(),
                concern && object.has("orderDelayed") && object.get("orderDelayed").getAsBoolean(), java.util.List.copyOf(events));
    }

    public boolean recorded(String action, String message, long expectedVersion) {
        return events.stream().anyMatch(event -> event.version() == expectedVersion + 1
                && event.action().equals(action) && event.message().equals(message));
    }

    public boolean concern() { return !orderNumber.isEmpty(); }

    private static UUID canonical(String value) {
        UUID id = UUID.fromString(value);
        if (!id.toString().equals(value)) throw new IllegalArgumentException("Invalid assistance UUID");
        return id;
    }
}
