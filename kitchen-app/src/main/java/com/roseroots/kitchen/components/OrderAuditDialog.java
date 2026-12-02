package com.roseroots.kitchen.components;

import com.google.gson.JsonObject;
import com.roseroots.kitchen.service.http.SpringBootKitchenService;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;
import javafx.application.Platform;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.Window;

public final class OrderAuditDialog extends Dialog<Void> {
    private final VBox entries = new VBox(8);
    private final Label title = label("");
    private final Label accepted = label("");
    private final Label packaging = PackagingLabel.label("");
    private final Label delay = label("");
    private final Label status = label("");
    private final ScrollPane scroll = new ScrollPane(entries);
    private final ComboBox<String> category = new ComboBox<>();
    private JsonObject snapshot;

    public static void showForSupervisor(Window owner, SpringBootKitchenService service, String order) {
        var actor = service.signedInStaff();
        if (actor == null || !"SUPERVISOR".equals(actor.role())) return;
        var dialog = new OrderAuditDialog(owner, () -> service.orderAudit(order));
        var stop = service.onOrdersChanged(() -> {
            if (actor != service.signedInStaff()) dialog.close();
        });
        dialog.setOnHidden(event -> stop.run());
        dialog.show();
    }

    public OrderAuditDialog(Window owner, Supplier<? extends CompletionStage<JsonObject>> load) {
        initOwner(owner);
        setTitle("Operational audit");
        category.getItems().add("All actions");
        category.getSelectionModel().selectFirst();
        category.setAccessibleText("Filter audit by action category");
        category.setOnAction(event -> render());
        var refresh = new Button("Refresh audit");
        refresh.setOnAction(event -> {
            refresh.setDisable(true);
            status.setText("Reading audit history...");
            load.get().whenComplete((result, failure) -> Platform.runLater(() -> {
                if (!isShowing()) return;
                refresh.setDisable(false);
                if (failure != null) {
                    status.setText("Could not read audit history. Refresh to retry.");
                    return;
                }
                if (!result.equals(snapshot)) {
                    snapshot = result;
                    title.setText(text(result, "orderNumber") + " | " + text(result, "destination"));
                    accepted.setText("Accepted " + OperationsTime.local(text(result, "acceptedAt")));
                    var plan = result.getAsJsonArray("packaging");
                    packaging.setVisible(plan != null && !plan.isEmpty());
                    if (packaging.isVisible()) {
                        packaging.setText(plan.asList().stream().map(element -> {
                            var line = element.getAsJsonObject();
                            return text(line, "dish") + ": " + PackagingLabel.split(line.get("quantity").getAsInt(),
                                    line.get("packagedQuantity").getAsInt())
                                    + ("CANCELLED".equals(text(line, "status")) ? " (Cancelled)" : "");
                        }).collect(java.util.stream.Collectors.joining("\n")));
                    }
                    String threshold = text(result, "delayAt");
                    delay.setText(threshold.isEmpty() ? "" : "Delay threshold " + OperationsTime.local(threshold));
                    delay.setVisible(!threshold.isEmpty());
                    for (var element : result.getAsJsonArray("events")) {
                        String name = text(element.getAsJsonObject(), "category");
                        if (!category.getItems().contains(name)) category.getItems().add(name);
                    }
                    render();
                }
                status.setText(result.get("truncated").getAsBoolean() ? "Showing the 200 most recent events." : "");
            }));
        });
        scroll.setFitToWidth(true);
        scroll.setPrefViewportWidth(Math.min(580, Math.max(270, owner.getWidth() - 60)));
        scroll.setPrefViewportHeight(Math.min(400, Math.max(145, owner.getHeight() - 200)));
        VBox.setVgrow(scroll, Priority.ALWAYS);
        title.getStyleClass().add("destination");
        packaging.managedProperty().bind(packaging.visibleProperty());
        packaging.setVisible(false);
        delay.managedProperty().bind(delay.visibleProperty());
        delay.setVisible(false);
        getDialogPane().setContent(new VBox(8, title, accepted, delay, new FlowPane(8, 4, category, refresh), status, scroll));
        getDialogPane().getButtonTypes().add(ButtonType.CLOSE);
        StaffDialogs.theme(this);
        setOnShown(event -> refresh.fire());
    }

    private void render() {
        if (snapshot == null) return;
        double position = scroll.getVvalue();
        entries.getChildren().clear();
        if (packaging.isVisible()) entries.getChildren().add(packaging);
        for (var element : snapshot.getAsJsonArray("events")) {
            var event = element.getAsJsonObject();
            String group = text(event, "category");
            if (!"All actions".equals(category.getValue()) && !group.equals(category.getValue())) continue;
            String actor = text(event, "actor");
            String role = text(event, "role");
            String action = group + " | " + actionLabel(group, text(event, "action"), text(event, "after"));
            String subject = text(event, "subject");
            String quantity = text(event, "quantity");
            String before = text(event, "before");
            String after = text(event, "after");
            var card = new VBox(4, label(action),
                    label(OperationsTime.local(text(event, "at")) + " | "
                            + (actor.isBlank() ? "Not recorded" : actor)
                            + (role.isEmpty() ? "" : " (" + role + ")")));
            if (!subject.isEmpty()) card.getChildren().add(label(subject.replace('_', ' ')));
            if (!quantity.isEmpty()) {
                card.getChildren().add(label("Units: " + quantity));
            } else if ("Preparation".equals(group) || "Handoff".equals(group)) {
                card.getChildren().add(label("Units: Not recorded"));
            }
            if (!after.isEmpty()) card.getChildren().add(label((before.isEmpty() ? "" : before + " to ") + after));
            String assignment = text(event, "assignment");
            if (!assignment.isEmpty()) card.getChildren().add(label("Assignment: " + assignment));
            String detail = text(event, "detail");
            if (!detail.isBlank()) {
                card.getChildren().add(label("Allergy review".equals(group) ? "Private reason: " + detail : detail));
            }
            card.getStyleClass().add("ticket");
            entries.getChildren().add(card);
        }
        if (entries.getChildren().isEmpty()) entries.getChildren().add(label("No recorded actions in this category."));
        scroll.setVvalue(position);
    }

    static String actionLabel(String group, String action, String after) {
        if ("Preparation".equals(group)) {
            return switch (action) {
                case "CLAIM", "CLAIMED" -> "Claimed";
                case "START", "STARTED" -> "Started preparing";
                case "READY" -> "Marked ready";
                default -> action.replace('_', ' ');
            };
        }
        if ("Handoff".equals(group)) {
            return switch (after) {
                case "SERVED" -> "Served";
                case "COLLECTED" -> "Collected";
                default -> action.replace('_', ' ');
            };
        }
        if ("Allergy review".equals(group)) {
            return switch (action) {
                case "APPROVE" -> "Approved";
                case "DECLINE" -> "Declined";
                default -> action.replace('_', ' ');
            };
        }
        return action.replace('_', ' ');
    }

    private static Label label(String text) {
        var label = new Label(text);
        label.setWrapText(true);
        return label;
    }

    private static String text(JsonObject object, String key) {
        var field = object.get(key);
        return field == null || field.isJsonNull() ? "" : field.getAsString();
    }
}
