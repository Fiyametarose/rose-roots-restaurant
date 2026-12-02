package com.roseroots.admin;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.Arrays;
import java.util.List;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.VBox;
import static com.roseroots.admin.CatalogControls.*;
import static com.roseroots.admin.CatalogWorkspace.*;

final class DishEditor extends BorderPane {
    private record Station(String id, String name, boolean active) {
        @Override public String toString() { return name + (active ? "" : " (inactive)"); }
    }

    DishEditor(CatalogWorkspace workspace, JsonObject dish, List<JsonObject> stations) {
        var name = input(dish, "name");
        var description = new TextArea(text(dish, "description"));
        description.setWrapText(true);
        description.setPrefRowCount(3);
        var category = workspace.categoryPicker("Choose a category or nested section", text(dish, "categoryId"));
        var cuisine = options("Ethiopian", "South Sudanese", "International");
        cuisine.setValue(dish == null ? null : cuisineName(text(dish, "cuisine")));
        var price = input(dish, "price");
        var serving = input(dish, "servingSize");
        var profile = dish != null && dish.get("preparation") instanceof JsonObject saved ? saved : null;
        var station = new ComboBox<Station>();
        station.setPromptText("Unconfigured");
        station.setId("dish-preparation-station");
        station.getItems().setAll(stations.stream().map(value -> new Station(text(value, "id"),
                text(value, "name"), value.get("active").getAsBoolean())).toList());
        station.setValue(station.getItems().stream().filter(item -> item.id().equals(text(profile, "stationId")))
                .findFirst().orElse(null));
        var duration = input(profile, "durationSeconds");
        duration.setId("dish-preparation-base");
        var upper = input(profile, "upperDurationSeconds");
        upper.setId("dish-preparation-upper");
        var order = new TextField(dish == null ? "10" : text(dish, "displayOrder"));
        boolean imported = !text(dish, "customerSourceId").isEmpty();
        if (imported) {
            serving.setPromptText("Unknown — manager review");
        }
        var available = options("Available", "Out of stock");
        available.setValue(dish == null || text(dish, "availability").equals("AVAILABLE") ? "Available" : "Out of stock");
        var ingredients = new TextArea(String.join("\n", strings(dish, "ingredients")));
        ingredients.setPrefRowCount(3);
        ingredients.setId("dish-safety-ingredients");
        ingredients.setPromptText("One ingredient per line");
        String[] allergenCodes = {"NUTS", "MILK", "EGGS", "WHEAT", "SOY", "FISH", "SHELLFISH"};
        var allergens = checkboxes(strings(dish, "allergens"), allergenCodes);
        var safety = dish != null && dish.get("safety") instanceof JsonObject review ? review : null;
        var crossContact = checkboxes(strings(safety, "crossContact"), allergenCodes);
        crossContact.setId("dish-safety-cross-contact");
        var ingredientsReviewed = reviewCheck(safety, "ingredientsReviewed", "Ingredient list reviewed");
        var allergensReviewed = reviewCheck(safety, "allergensReviewed", "Declared allergens reviewed");
        var crossContactReviewed = reviewCheck(safety, "crossContactReviewed", "Cross-contact assessed");
        var optionsReviewed = reviewCheck(safety, "optionsReviewed", "All listed options and their allergen declarations reviewed");
        var verify = reviewCheck(null, "verify", "Verify safety information when I save");
        var reviewStatus = switch (text(safety, "status")) {
            case "VERIFIED" -> "Verified";
            case "REVIEW_REQUIRED" -> "Review required after changes";
            case "NEEDS_REVIEW" -> "Needs review";
            default -> "Incomplete";
        };
        String verifier = text(safety, "verifiedBy");
        var recorded = verifier.isBlank() ? "" : "Last verified by " + verifier + " · "
                + java.time.format.DateTimeFormatter.ofLocalizedDateTime(java.time.format.FormatStyle.MEDIUM)
                .withZone(java.time.ZoneId.systemDefault()).format(java.time.Instant.parse(text(safety, "verifiedAt")));
        var dietary = checkboxes(strings(dish, "dietaryTags"), "VEGETARIAN", "VEGAN", "GLUTEN_FREE", "DAIRY_FREE", "FASTING_FRIENDLY");
        var customizations = new CustomizationEditor(rows(dish, "customizationGroups"),
                text(dish, "id"), rows(profile, "options"));
        var identity = new BorderPane(field("Item name", name));
        if (!text(dish, "imageReference").isBlank()) {
            var preview = workspace.photoPreview(dish, 56);
            preview.getStyleClass().add("photo-preview");
            preview.setPrefSize(88, 56);
            preview.setMaxSize(88, 56);
            preview.setAccessibleText("Saved dish photo");
            BorderPane.setAlignment(preview, Pos.CENTER);
            BorderPane.setMargin(preview, new Insets(0, 0, 0, 12));
            identity.setRight(preview);
        }
        var details = panel("Dish Details", content(
                identity,
                field("Category / subcategory", category),
                field("Description", description),
                field("Cuisine", cuisine),
                field("Price (" + workspace.currency() + ")", price),
                field("Serving size", serving),
                field("Preparation station", station),
                field("Base preparation duration (seconds)", duration),
                field("Upper preparation duration (seconds, optional)", upper),
                field("Display order", order),
                field("Availability", available)));
        var photo = new DishPhotoPane(workspace, dish);
        var safetyPanel = panel("Food safety", content(
                label(reviewStatus, "field-label"),
                safetyNote("An empty list does not establish that allergens are absent. Check the current recipe and every listed option before verifying."),
                field("Ingredients", ingredients),
                field("Declared allergens", allergens),
                field("Recorded cross-contact risks", crossContact),
                ingredientsReviewed, allergensReviewed, crossContactReviewed, optionsReviewed, verify,
                safetyNote(recorded),
                safetyNote("Changes to ingredients, allergens or options require renewed verification."),
                sourceReview(dish)));
        var metadata = new VBox(14, safetyPanel,
                panel("Images & Customization", content(photo, field("Dietary classifications", dietary), customizations)));

        var save = button("Save Dish", () -> {
            try {
                var payload = new JsonObject();
                payload.addProperty("name", required(name.getText(), "Enter an item name."));
                payload.addProperty("description", required(description.getText(), "Enter a description."));
                payload.addProperty("categoryId", required(selectedCategory(category), "Select a category or nested section."));
                payload.addProperty("cuisine", token(required(cuisine.getValue(), "Select a cuisine.")));
                payload.addProperty("price", money(price.getText()));
                payload.addProperty("servingSize", imported ? serving.getText().strip()
                        : required(serving.getText(), "Enter a serving size."));
                payload.addProperty("displayOrder", integer(order.getText(), 0, Integer.MAX_VALUE, "Display order"));
                payload.addProperty("availability", available.getValue().equals("Available") ? "AVAILABLE" : "SOLD_OUT");
                payload.add("ingredients", array(ingredients.getText().lines().map(String::strip)
                        .filter(value -> !value.isEmpty()).toList()));
                payload.add("allergens", selections(allergens));
                var safetyInput = new JsonObject();
                safetyInput.add("crossContact", selections(crossContact));
                for (var check : List.of(ingredientsReviewed, allergensReviewed, crossContactReviewed, optionsReviewed, verify)) {
                    safetyInput.addProperty((String) check.getUserData(), check.isSelected());
                }
                payload.add("safetyUpdate", safetyInput);
                payload.add("dietaryTags", selections(dietary));
                var groups = customizations.payload();
                payload.add("customizationGroups", groups);
                var workloads = customizations.workloads(groups);
                if (dish != null) payload.addProperty("expectedVersion", dish.get("version").getAsLong());
                if (dish == null || profile != null || station.getValue() != null || !duration.getText().isBlank()
                        || !upper.getText().isBlank() || !workloads.isEmpty()) {
                    if (station.getValue() == null) throw new IllegalArgumentException("Choose a preparation station.");
                    var preparation = new JsonObject();
                    preparation.addProperty("stationId", station.getValue().id());
                    int base = integer(duration.getText(), 1, 86400, "Base preparation duration");
                    preparation.addProperty("durationSeconds", base);
                    if (!upper.getText().isBlank()) {
                        preparation.addProperty("upperDurationSeconds", integer(upper.getText(), base, 86400, "Upper preparation duration"));
                    }
                    preparation.add("options", workloads);
                    payload.add("preparation", preparation);
                }
                if (!photo.retainedReference().isEmpty()) {
                    payload.addProperty("imageReference", photo.retainedReference());
                }
                workspace.saveDish(dish, payload, photo.draft());
            } catch (IllegalArgumentException error) {
                workspace.invalid(error.getMessage());
            }
        });
        save.disableProperty().bind(photo.busy);
        var cancel = button("Cancel", workspace::returnToMenu);
        cancel.getStyleClass().add("secondary");
        var form = new ScrollPane(paired(details, metadata));
        form.setFitToWidth(true);
        form.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        form.getStyleClass().add("admin-workspace-scroll");
        setCenter(form);

        var actions = new FlowPane(8, 5, save, cancel);
        actions.getStyleClass().add("dish-editor-actions");
        setBottom(actions);
    }

    private static TextField input(JsonObject row, String key) {
        return new TextField(text(row, key));
    }

    private static javafx.scene.control.Label safetyNote(String text) {
        var note = label(text, "muted");
        note.setWrapText(true);
        note.setMaxWidth(Double.MAX_VALUE);
        note.setMinHeight(javafx.scene.layout.Region.USE_PREF_SIZE);
        return note;
    }

    private static CheckBox reviewCheck(JsonObject safety, String key, String title) {
        var check = new CheckBox(title);
        check.setId("dish-safety-" + key);
        check.setUserData(key);
        check.setWrapText(true);
        check.setSelected(safety != null && safety.has(key) && safety.get(key).getAsBoolean());
        return check;
    }

    private static VBox sourceReview(JsonObject dish) {
        var review = new VBox(5);
        if (dish != null && dish.get("sourceDetails") instanceof JsonObject source) {
            review.getChildren().add(label("Customer source metadata — unverified", "field-label"));
            review.getChildren().add(safetyNote("Reported allergens: " + reported(source, "reportedAllergens")
                    + " · Cross-contact: " + reported(source, "reportedCrossContact")));
            review.getChildren().add(safetyNote("Reported diets: " + reported(source, "reportedDietaryTags")));
            if (source.get("reportedChoiceAllergens") instanceof JsonObject choices && !choices.isEmpty()) {
                choices.keySet().stream().sorted().forEach(choice -> review.getChildren().add(
                        safetyNote(choice + ": " + reported(choices, choice))));
            }
        }
        review.setManaged(!review.getChildren().isEmpty());
        return review;
    }

    private static String reported(JsonObject source, String key) {
        var values = strings(source, key);
        return values.isEmpty() ? "none recorded" : String.join(", ", values);
    }

    private static FlowPane checkboxes(List<String> selected, String... values) {
        var pane = new FlowPane(12, 8);
        Arrays.stream(values).forEach(value -> {
            var choice = new CheckBox(words(value));
            choice.setUserData(value);
            choice.setSelected(selected.contains(value));
            pane.getChildren().add(choice);
        });
        return pane;
    }

    private static JsonArray selections(FlowPane options) {
        return array(options.getChildren().stream().map(CheckBox.class::cast).filter(CheckBox::isSelected)
                .map(box -> (String) box.getUserData()).toList());
    }
}
