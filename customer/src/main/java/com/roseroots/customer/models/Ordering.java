package com.roseroots.customer.models;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

public final class Ordering {
    private Ordering() {}

    public static UUID canonicalId(String value) {
        var id = UUID.fromString(value);
        if (!id.toString().equals(value)) throw new IllegalArgumentException("Expected canonical UUID");
        return id;
    }

    public record Line(UUID clientLineId, String menuItemId, int quantity,
                       Map<String, Set<String>> selections, AllergyDeclaration allergy,
                       String instructions, int packagedQuantity) {
        public Line(UUID clientLineId, String menuItemId, int quantity, Map<String, Set<String>> selections,
                    AllergyDeclaration allergy, String instructions) {
            this(clientLineId, menuItemId, quantity, selections, allergy, instructions, 0);
        }
        public Line {
            if (packagedQuantity < 0 || packagedQuantity > quantity) throw new IllegalArgumentException("Invalid packaging quantity");
            selections = selections.entrySet().stream().collect(Collectors.toUnmodifiableMap(
                    Map.Entry::getKey, entry -> Set.copyOf(entry.getValue())));
        }
    }

    public record Draft(UUID sessionId, ServiceMode mode, AllergyDeclaration visitAllergy, List<Line> lines) {
        public Draft { lines = List.copyOf(lines); }
    }

    public record Option(UUID groupId, UUID optionId, String name, long unitAdjustmentMinor) {}

    public record Price(UUID clientLineId, UUID menuItemId, String name, int quantity,
                        long baseUnitMinor, List<Option> options, long extendedMinor, int packagedQuantity) {
        public Price(UUID clientLineId, UUID menuItemId, String name, int quantity, long baseUnitMinor,
                     List<Option> options, long extendedMinor) {
            this(clientLineId, menuItemId, name, quantity, baseUnitMinor, options, extendedMinor, 0);
        }
        public Price {
            if (packagedQuantity < 0 || packagedQuantity > quantity) throw new IllegalArgumentException("Invalid packaging quantity");
            options = List.copyOf(options);
        }
    }

    public record Totals(long subtotalMinor, long serviceMinor, long taxMinor, long totalMinor, String currency) {}

    public record Quote(UUID id, UUID sessionId, Instant expiresAt, List<Price> lines, Totals totals) {
        public Quote { lines = List.copyOf(lines); }
    }

    public enum Status { RECEIVED, PREPARING, READY, SERVED, COLLECTED, CANCELLED }

    public enum Review {
        NOT_REQUIRED, PENDING_ALLERGY_REVIEW, CLARIFICATION_REQUESTED, DEFERRED,
        CUSTOMER_APPROVAL_REQUIRED, APPROVED_FOR_PREPARATION, DECLINED
    }

    public record Feedback(boolean eligible, Integer rating) {}

    public record AcceptedLine(UUID id, Price pricing, AllergyDeclaration allergy, String instructions,
                               Status preparation, Review review, boolean billable, String reviewMessage,
                               long version, boolean changeAllowed, String changeBlockedReason, Feedback feedback,
                               Integer allocatedReadyQuantity, Integer allocatedHandedOffQuantity,
                               Integer allocatedOutstandingQuantity) {
        public AcceptedLine(UUID id, Price pricing, AllergyDeclaration allergy, String instructions,
                            Status preparation, Review review, boolean billable, String reviewMessage,
                            long version, boolean changeAllowed, String changeBlockedReason, Feedback feedback,
                            Integer allocatedReadyQuantity) {
            this(id, pricing, allergy, instructions, preparation, review, billable, reviewMessage, version,
                    changeAllowed, changeBlockedReason, feedback, allocatedReadyQuantity, null, null);
        }

        public AcceptedLine(UUID id, Price pricing, AllergyDeclaration allergy, String instructions,
                            Status preparation, Review review, boolean billable, String reviewMessage,
                            long version, boolean changeAllowed, String changeBlockedReason, Feedback feedback) {
            this(id, pricing, allergy, instructions, preparation, review, billable, reviewMessage,
                    version, changeAllowed, changeBlockedReason, feedback, null, null, null);
        }

        public int readyQuantity() {
            if (allocatedReadyQuantity != null) return allocatedReadyQuantity;
            return preparation == Status.READY ? pricing.quantity() : 0;
        }

        public int handedOffQuantity() {
            if (allocatedHandedOffQuantity != null) return allocatedHandedOffQuantity;
            return preparation == Status.SERVED || preparation == Status.COLLECTED ? pricing.quantity() : 0;
        }

        public int outstandingQuantity() {
            if (allocatedOutstandingQuantity != null) return allocatedOutstandingQuantity;
            return switch (preparation) {
                case RECEIVED, PREPARING -> pricing.quantity();
                case READY, SERVED, COLLECTED, CANCELLED -> 0;
            };
        }
        public AcceptedLine(UUID id, Price pricing, AllergyDeclaration allergy, String instructions,
                            Status preparation, Review review, boolean billable, String reviewMessage) {
            this(id, pricing, allergy, instructions, preparation, review, billable, reviewMessage,
                    0, false, "", new Feedback(false, null), null, null, null);
        }
    }

    public record Accepted(UUID id, UUID sessionId, ServiceMode mode, Status status, Instant acceptedAt,
                           AllergyDeclaration visitAllergy, List<AcceptedLine> lines, Totals totals, long version,
                           Feedback feedback, String orderNumber) {
        public Accepted(UUID id, UUID sessionId, ServiceMode mode, Status status, Instant acceptedAt,
                        AllergyDeclaration visitAllergy, List<AcceptedLine> lines, Totals totals, long version,
                        Feedback feedback) {
            this(id, sessionId, mode, status, acceptedAt, visitAllergy, lines, totals, version, feedback, null);
        }
        public String displayReference() {
            return orderNumber != null ? orderNumber : "#" + id.toString().substring(0, 8).toUpperCase(java.util.Locale.ROOT);
        }
        public Accepted(UUID id, UUID sessionId, ServiceMode mode, Status status, Instant acceptedAt,
                        AllergyDeclaration visitAllergy, List<AcceptedLine> lines, Totals totals) {
            this(id, sessionId, mode, status, acceptedAt, visitAllergy, lines, totals, 0, new Feedback(false, null));
        }
        public Accepted { lines = List.copyOf(lines); }
    }
}
