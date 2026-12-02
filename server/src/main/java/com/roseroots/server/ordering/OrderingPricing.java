package com.roseroots.server.ordering;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.roseroots.server.catalog.CatalogData.Allergen;
import com.roseroots.server.catalog.CatalogData.Dish;
import com.roseroots.server.catalog.CatalogService;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import static com.roseroots.server.ordering.OrderingJson.*;

@Component
@Profile("catalog")
class OrderingPricing {
    private static final Set<String> ALLERGENS = Set.of("MILK", "EGGS", "WHEAT", "PEANUTS",
            "TREE_NUTS", "SOY", "FISH", "SHELLFISH", "NUTS_UNSPECIFIED");

    record Line(UUID menuItemId, ObjectNode pricing, JsonNode allergy, String instructions,
                ObjectNode risk, boolean ingredientsKnown) {}

    record Price(List<Line> lines, long subtotal) {
        ObjectNode snapshot() {
            ArrayNode pricedLines = array();
            lines.forEach(line -> pricedLines.add(line.pricing()));
            ObjectNode result = object();
            result.set("lines", pricedLines);
            result.set("totals", totals(subtotal));
            return result;
        }
    }

    private final CatalogService catalog;
    private final String currency;

    OrderingPricing(CatalogService catalog, @Value("${rose.catalog.currency}") String currency) {
        this.catalog = catalog;
        this.currency = currency;
    }

    static ObjectNode totals(long subtotal) {
        return object().put("subtotalMinor", subtotal).put("serviceMinor", 0).put("taxMinor", 0)
                .put("totalMinor", subtotal).put("currency", "KES");
    }

    static ObjectNode draft(JsonNode body) {
        ObjectNode draft = object();
        draft.put("sessionId", id(body, "sessionId").toString());
        draft.set("visitAllergy", body.get("visitAllergy"));
        draft.set("lines", list(body, "lines", 1, 100));
        return draft;
    }

    Price price(JsonNode draft, String mode) {
        return price(draft, mode, false);
    }

    Price priceFromSnapshot(JsonNode draft, String mode) {
        return price(draft, mode, true);
    }

    private Price price(JsonNode draft, String mode, boolean snapshot) {
        if (!currency.equalsIgnoreCase("KES")) {
            throw new OrderingProblem(503, "SERVICE_UNAVAILABLE", "The catalog currency is unavailable for v1 ordering.");
        }
        JsonNode visit = declaration(draft.get("visitAllergy"));
        var seen = new HashSet<UUID>();
        var dishes = new HashMap<UUID, Dish>();
        var lines = new ArrayList<Line>();
        ArrayNode violations = array();
        long subtotal = 0;
        for (JsonNode line : draft.get("lines")) {
            if (line.has("packagedQuantity")) {
                fields(line, "clientLineId", "menuItemId", "quantity", "selections", "allergy",
                        "preparationInstructions", "packagedQuantity");
            } else {
                fields(line, "clientLineId", "menuItemId", "quantity", "selections", "allergy", "preparationInstructions");
            }
            UUID clientLineId = id(line, "clientLineId");
            if (!seen.add(clientLineId)) {
                throw invalidSelection("Client line IDs must be unique.");
            }
            UUID itemId = id(line, "menuItemId");
            Dish dish = dishes.computeIfAbsent(itemId, id -> requireDish(id, snapshot));
            int quantity = (int) integer(line, "quantity", 1, 99);
            int packaged = line.has("packagedQuantity")
                    ? (int) integer(line, "packagedQuantity", 0, quantity) : 0;
            if (packaged > 0 && !"DINE_IN".equals(mode)) {
                throw invalidSelection("Packaging preference applies only to dine-in.");
            }
            JsonNode allergy = declaration(line.get("allergy"));
            String instructions = text(line, "preparationInstructions", 240);
            JsonNode selections = list(line, "selections", 0, 30);
            ArrayNode options = options(dish, selections);
            long baseUnit = minor(dish.price());
            long unit = baseUnit;
            for (JsonNode option : options) {
                unit += option.path("unitAdjustmentMinor").longValue();
            }
            long extended = amount(unit * quantity);
            subtotal = amount(subtotal + extended);
            ObjectNode pricing = object().put("clientLineId", clientLineId.toString()).put("menuItemId", itemId.toString())
                    .put("name", dish.name()).put("quantity", quantity).put("baseUnitMinor", baseUnit)
                    .put("extendedMinor", extended);
            if (packaged > 0) pricing.put("packagedQuantity", packaged);
            pricing.set("options", options);
            ObjectNode risk = risk(dish, visit, allergy, selections, violations, lines.size());
            lines.add(new Line(itemId, pricing, allergy, instructions, risk,
                    dish.ingredients() != null && dish.ingredients().stream().anyMatch(value -> !value.isBlank())));
        }
        if (!violations.isEmpty()) {
            throw new OrderingProblem(422, "ALLERGEN_CONFLICT",
                    "A selected configuration was blocked because of a declared allergy.", violations);
        }
        return new Price(List.copyOf(lines), subtotal);
    }

    private Dish requireDish(UUID id, boolean snapshot) {
        try {
            return snapshot ? catalog.readOrderableSnapshot(id) : catalog.requireOrderable(id);
        } catch (ResponseStatusException e) {
            throw new OrderingProblem(422, "ITEM_UNAVAILABLE", "A selected dish is unavailable.");
        }
    }

    private static ArrayNode options(Dish dish, JsonNode requested) {
        var choicesByGroup = new HashMap<UUID, Set<UUID>>();
        for (JsonNode selection : requested) {
            fields(selection, "groupId", "optionIds");
            var choices = new HashSet<UUID>();
            for (JsonNode option : list(selection, "optionIds", 1, 30)) {
                if (!option.isTextual() || !choices.add(id(option.textValue()))) {
                    throw invalidSelection("Choose each option at most once.");
                }
            }
            if (choicesByGroup.putIfAbsent(id(selection, "groupId"), choices) != null) {
                throw invalidSelection("Choose each customization group at most once.");
            }
        }
        ArrayNode result = array();
        for (var group : dish.customizationGroups()) {
            UUID groupId = com.roseroots.server.catalog.CatalogData.orderingId(group.id(), dish.id() + "/group/");
            Set<UUID> selected = choicesByGroup.getOrDefault(groupId, Set.of());
            if (selected.size() < group.minimum() || selected.size() > group.maximum()) {
                throw invalidSelection("A customization group does not meet its selection limits.");
            }
            choicesByGroup.remove(groupId);
            int matched = 0;
            for (var choice : group.choices()) {
                UUID optionId = com.roseroots.server.catalog.CatalogData.orderingId(choice.id(), groupId + "/option/");
                if (selected.contains(optionId)) {
                    result.add(object().put("groupId", groupId.toString()).put("optionId", optionId.toString())
                            .put("name", choice.name()).put("unitAdjustmentMinor", minor(choice.priceAdjustment())));
                    matched++;
                }
            }
            if (matched != selected.size()) {
                throw invalidSelection("An option does not belong to the selected customization group.");
            }
        }
        if (!choicesByGroup.isEmpty() || result.size() > 100) {
            throw invalidSelection("The selected customization groups are invalid.");
        }
        return result;
    }

    private static JsonNode declaration(JsonNode node) {
        try {
            fields(node, "kind", "allergens", "other");
            String kind = choice(node, "kind", "UNREVIEWED", "NONE", "DISCLOSED");
            var seen = new HashSet<String>();
            JsonNode allergens = list(node, "allergens", 0, 9);
            String other = text(node, "other", 240);
            for (JsonNode tag : allergens) {
                if (!ALLERGENS.contains(tag.asText()) || !seen.add(tag.asText())) {
                    throw new OrderingProblem(400, "INVALID_ALLERGY_DECLARATION", "Invalid allergen declaration.");
                }
            }
            if (kind.equals("DISCLOSED") ? seen.isEmpty() && other.isBlank() : !seen.isEmpty() || !other.isEmpty()) {
                throw new OrderingProblem(400, "INVALID_ALLERGY_DECLARATION", "The allergy declaration is inconsistent.");
            }
        } catch (OrderingProblem problem) {
            if (!"BAD_REQUEST".equals(problem.code)) throw problem;
            throw new OrderingProblem(400, "INVALID_ALLERGY_DECLARATION", problem.getMessage());
        }
        return node;
    }

    private static ObjectNode risk(Dish dish, JsonNode visit, JsonNode line, JsonNode selections,
                                   ArrayNode violations, int lineIndex) {
        var disclosed = new LinkedHashSet<String>();
        visit.get("allergens").forEach(tag -> disclosed.add(tag.asText()));
        line.get("allergens").forEach(tag -> disclosed.add(tag.asText()));
        ObjectNode risk = object();
        var known = new ArrayList<>(dish.allergens());
        String linePointer = "/lines/" + lineIndex;
        addAllergyViolation(violations, linePointer, matches(disclosed, known), "CATALOG",
                "Catalog ingredient or option conflicts with declared allergens: ");
        var selected = new HashMap<String, String>();
        for (int group = 0; group < selections.size(); group++) {
            var selection = selections.get(group);
            var ids = selection.path("optionIds");
            for (int option = 0; option < ids.size(); option++) {
                selected.put(id(selection.get("groupId").asText()) + "/" + id(ids.get(option).asText()),
                        linePointer + "/selections/" + group + "/optionIds/" + option);
            }
        }
        var reported = dish.sourceDetails() == null || dish.sourceDetails().reportedChoiceAllergens() == null
                ? java.util.Map.<String, List<Allergen>>of() : dish.sourceDetails().reportedChoiceAllergens();
        for (var group : dish.customizationGroups()) {
            UUID groupId = com.roseroots.server.catalog.CatalogData.orderingId(group.id(), dish.id() + "/group/");
            for (var choice : group.choices()) {
                UUID optionId = com.roseroots.server.catalog.CatalogData.orderingId(choice.id(), groupId + "/option/");
                var pointer = selected.get(groupId + "/" + optionId);
                if (pointer == null) continue;
                known.addAll(choice.allergens());
                var confirmed = matches(disclosed, choice.allergens());
                addAllergyViolation(violations, pointer, confirmed, "CATALOG",
                        "Catalog ingredient or option conflicts with declared allergens: ");
                var additional = array();
                matches(disclosed, reported.getOrDefault(choice.id(), List.of())).forEach(tag -> {
                    if (confirmed.valueStream().noneMatch(tag::equals)) additional.add(tag);
                });
                addAllergyViolation(violations, pointer, additional, "UNVERIFIED_OPTION_REPORT",
                        "A selected option has an unverified report involving these declared allergens: ");
            }
        }
        risk.set("ingredientMatches", matches(disclosed, known));
        var crossContact = new ArrayList<>(dish.safety().crossContact());
        if (dish.sourceDetails() != null && dish.sourceDetails().reportedCrossContact() != null) {
            crossContact.addAll(dish.sourceDetails().reportedCrossContact());
        }
        risk.set("crossContactMatches", matches(disclosed, crossContact));
        var evidence = risk.putObject("catalogSafety").put("status", dish.safety().status().name())
                .put("dishVersion", dish.version());
        if (dish.safety().verifiedVersion() != null) evidence.put("verifiedVersion", dish.safety().verifiedVersion());
        // The current catalog does not verify cross-contact and choice safety for every dish.
        return risk.put("unresolved", visit.path("kind").asText().equals("DISCLOSED")
                || line.path("kind").asText().equals("DISCLOSED"));
    }

    private static void addAllergyViolation(ArrayNode violations, String pointer, ArrayNode allergens,
                                            String source, String message) {
        if (allergens.isEmpty() || violations.size() >= 200) return;
        var names = new ArrayList<String>();
        allergens.forEach(tag -> names.add(tag.asText()));
        var violation = object().put("pointer", pointer).put("code", "ALLERGEN_CONFLICT")
                .put("message", message + String.join(", ", names) + ".").put("allergySource", source);
        violation.set("allergens", allergens);
        violations.add(violation);
    }

    private static ArrayNode matches(Set<String> disclosed, List<Allergen> reported) {
        ArrayNode matches = array();
        for (String tag : disclosed) {
            boolean nut = Set.of("NUTS_UNSPECIFIED", "PEANUTS", "TREE_NUTS").contains(tag);
            if (reported != null && reported.stream().anyMatch(allergen -> allergen.name().equals(tag)
                    || allergen == Allergen.NUTS && nut)) {
                matches.add(tag);
            }
        }
        return matches;
    }

    private static OrderingProblem invalidSelection(String detail) {
        return new OrderingProblem(422, "INVALID_SELECTION", detail);
    }

    private static long minor(BigDecimal amount) { return amount.movePointRight(2).longValueExact(); }

    static long amount(long minor) {
        if (minor < 0 || minor > MAX_SAFE) {
            throw invalidSelection("The calculated amount is outside the supported range.");
        }
        return minor;
    }
}
