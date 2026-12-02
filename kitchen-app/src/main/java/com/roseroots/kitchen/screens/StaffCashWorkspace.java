package com.roseroots.kitchen.screens;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.roseroots.kitchen.components.CashCollectionDialog;
import com.roseroots.kitchen.service.http.SpringBootKitchenService;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.util.Duration;

public final class StaffCashWorkspace extends VBox {
    private final SpringBootKitchenService service;
    private final VBox payments = new VBox(10);
    private final VBox refunds = new VBox(6);
    private final Label status = new Label();
    private JsonArray displayed;
    private boolean busy;
    private final java.util.function.Consumer<JsonArray> observed;
    private boolean displayedOnDuty;

    public StaffCashWorkspace(SpringBootKitchenService service, java.util.function.Consumer<JsonArray> observed) {
        super(8);
        this.service = service;
        this.observed = observed;
        var refresh = new Button("Refresh payments");
        refresh.setOnAction(event -> load());
        status.setWrapText(true);
        var scroll = new ScrollPane(new VBox(10, refunds, payments));
        scroll.setFitToWidth(true);
        VBox.setVgrow(scroll, Priority.ALWAYS);
        getChildren().addAll(refresh, status, scroll);
        var poll = new Timeline(new KeyFrame(Duration.seconds(4), event -> load()));
        poll.setCycleCount(Timeline.INDEFINITE);
        sceneProperty().addListener((property, oldScene, scene) -> {
            if (scene == null) poll.stop();
            else {
                load();
                poll.play();
            }
        });
    }

    private void load() {
        var actor = service.signedInStaff();
        if (busy || actor == null || getScene() == null) return;
        busy = true;
        service.takeawayRefunds().whenComplete((list, failure) -> Platform.runLater(() -> {
            if (getScene() == null || actor != service.signedInStaff()) return;
            if (failure == null) refunds.getChildren().setAll(list.asList().stream()
                    .map(value -> refundCard(value.getAsJsonObject())).toList());
        }));
        service.cashRequests().whenComplete((list, error) -> Platform.runLater(() -> {
            busy = false;
            if (getScene() == null || actor != service.signedInStaff()) return;
            if (error != null) {
                displayed = null;
                payments.getChildren().clear();
                status.setText("Could not load cash requests. Retrying.");
            } else {
                observed.accept(list);
                if (!list.equals(displayed) || displayedOnDuty != service.waiterOnDuty()) {
                    displayedOnDuty = service.waiterOnDuty();
                    displayed = list;
                    payments.getChildren().setAll(list.asList().stream().map(e -> card(e.getAsJsonObject())).toList());
                }
                boolean takeaway = list.asList().stream().anyMatch(entry -> entry.getAsJsonObject().has("takeawayCheckout"));
                status.setText(list.isEmpty() ? "No pending cash requests." : takeaway
                        ? "Takeaway cash is recorded before the order reaches Kitchen."
                        : "Confirm only after receiving the full cash amount.");
            }
        }));
    }

    private VBox refundCard(JsonObject refund) {
        String summary = "Refund due | " + refund.get("pickupReference").getAsString() + " | "
                + refund.get("dish").getAsString() + " | " + CashCollectionDialog.money(refund.get("amountMinor").getAsLong());
        var label = new Label(summary);
        label.setWrapText(true);
        var action = new Button("Confirm cash returned");
        action.setDisable("WAITER".equals(service.signedInStaff().role()) && !service.waiterOnDuty());
        action.setOnAction(event -> {
            var confirm = new javafx.scene.control.Alert(javafx.scene.control.Alert.AlertType.CONFIRMATION,
                    summary + "\nConfirm only after physically returning the exact amount.",
                    javafx.scene.control.ButtonType.CANCEL, javafx.scene.control.ButtonType.OK);
            confirm.initOwner(getScene().getWindow());
            com.roseroots.kitchen.components.StaffDialogs.theme(confirm);
            if (confirm.showAndWait().orElse(javafx.scene.control.ButtonType.CANCEL) != javafx.scene.control.ButtonType.OK) return;
            action.setDisable(true);
            service.returnTakeawayCash(refund.get("itemId").getAsString()).whenComplete((result, failure) -> Platform.runLater(() -> {
                if (failure != null) status.setText("Refund could not be confirmed. Check the latest record.");
                load();
            }));
        });
        var box = new VBox(5, label, action);
        box.getStyleClass().add("ticket");
        return box;
    }

    private VBox card(JsonObject request) {
        var serviceDetails = request.getAsJsonObject("service");
        String destination = "DINE_IN".equals(serviceDetails.get("mode").getAsString())
                ? "Table " + serviceDetails.get("tableNumber").getAsString()
                : "Pickup " + serviceDetails.get("pickupReference").getAsString();
        String orders = request.getAsJsonArray("orders").asList().stream().map(row ->
                row.getAsJsonObject().get("orderNumber").getAsString()).collect(java.util.stream.Collectors.joining(", "));
        long due = request.get("amountMinor").getAsLong();
        boolean takeaway = request.has("takeawayCheckout");
        var heading = new Label(destination + (orders.isBlank() && takeaway ? " | Takeaway checkout"
                : " | Orders " + orders) + " | " + CashCollectionDialog.money(due));
        heading.setWrapText(true);
        var box = new VBox(5, heading);
        box.getStyleClass().add("ticket");
        if (request.has("collection")) {
            var saved = request.getAsJsonObject("collection");
            var details = new Label("Earlier cash record | " + saved.get("collector").getAsString()
                    + " | Received " + CashCollectionDialog.money(saved.get("receivedMinor").getAsLong())
                    + " | Change " + CashCollectionDialog.money(saved.get("changeMinor").getAsLong()));
            details.setWrapText(true);
            box.getChildren().add(details);
            if (takeaway) {
                var recover = new Button("Retry paid checkout release");
                recover.setOnAction(event -> {
                    recover.setDisable(true);
                    service.collectCash(request.get("id").getAsString(), saved.get("paymentVersion").getAsLong(),
                            saved.get("receivedMinor").getAsLong()).whenComplete((result, failure) -> Platform.runLater(() -> {
                                recover.setDisable(false);
                                if (failure != null) status.setText("Could not release this recorded payment. Ask a Manager for help.");
                                load();
                            }));
                });
                box.getChildren().add(recover);
            }
        } else if (request.get("cancellationRequested").getAsBoolean()) {
            box.getChildren().add(new Label("Cancellation requested. Ask a Manager to review."));
        } else {
            var collect = new Button("Collect cash");
            collect.setDisable("WAITER".equals(service.signedInStaff().role()) && !service.waiterOnDuty());
            collect.setAccessibleText("Collect cash for " + destination + ", orders " + orders);
            collect.setOnAction(event -> {
                var actor = service.signedInStaff();
                busy = true;
                var amount = CashCollectionDialog.show(getScene().getWindow(), destination + " | " + orders, due);
                if (amount.isEmpty() || actor != service.signedInStaff()) {
                    busy = false;
                    return;
                }
                collect.setDisable(true);
                service.collectCash(request.get("id").getAsString(), request.get("version").getAsLong(), amount.get())
                        .whenComplete((result, failure) -> Platform.runLater(() -> {
                            busy = false;
                            if (actor != service.signedInStaff() || getScene() == null) return;
                            if (failure != null) status.setText("Collection could not be confirmed. Check the latest record before retrying.");
                            displayed = null;
                            load();
                        }));
            });
            box.getChildren().add(collect);
        }
        return box;
    }
}
