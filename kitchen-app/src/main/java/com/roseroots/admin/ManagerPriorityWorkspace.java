package com.roseroots.admin;

import com.google.gson.JsonObject;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.VBox;

final class ManagerPriorityWorkspace extends VBox {
    private final AdminApi api;
    private final Runnable expired;
    private final VBox orders = new VBox(8);
    private final Button refresh = new Button("Refresh queue");
    private final Button next = new Button("Next page");
    private final Label status = new Label();
    private String cursor;
    private String displayedCursor;
    private final ManagerRefresh<JsonObject> updates;
    private JsonObject displayed;
    private final java.util.Map<Label, java.time.Instant> timers = new java.util.LinkedHashMap<>();
    private java.time.Instant serverTime;
    private long receivedAt;
    private java.util.Map<javafx.scene.Node, Object> savedControls = java.util.Map.of();

    ManagerPriorityWorkspace(AdminApi api, Runnable expired) {
        super(10);
        this.api = api;
        this.expired = expired;
        updates = new ManagerRefresh<>(this, expired, this::poll);
        status.setWrapText(true);
        var heading = new Label("Kitchen priority management");
        heading.getStyleClass().add("heading");
        refresh.setOnAction(event -> load(null));
        next.setOnAction(event -> load(cursor));
        getChildren().addAll(heading, new FlowPane(8, 5, refresh, next), status, orders);
        var clock = new javafx.animation.Timeline(new javafx.animation.KeyFrame(javafx.util.Duration.seconds(1), event -> updateElapsed()));
        clock.setCycleCount(javafx.animation.Timeline.INDEFINITE);
        sceneProperty().addListener((property, oldScene, newScene) -> {
            if (newScene == null) clock.stop();
            else clock.play();
        });
        load(null);
    }

    private void load(String requestedCursor) {
        run(() -> api.priorityQueue(requestedCursor), page -> show(page, requestedCursor));
    }

    private void poll() {
        if (refresh.isDisabled()) return;
        String requested = displayedCursor;
        updates.read(() -> api.priorityQueue(requested), page -> {
            syncTime(page);
            if (displayed != null && page.get("tickets").equals(displayed.get("tickets"))
                    && page.get("nextCursor").equals(displayed.get("nextCursor"))) return;
            if (displayed != null && (ManagerRefresh.edited(orders, savedControls) || ManagerRefresh.hasFocus(orders))) {
                status.setText("Orders changed. Your reason is preserved. Use Refresh queue to review the latest orders.");
            } else show(page, requested);
        }, status::setText);
    }

    private void show(JsonObject page, String requestedCursor) {
        displayed = page;
        displayedCursor = requestedCursor;
        syncTime(page);
        timers.clear();
        orders.getChildren().clear();
        page.getAsJsonArray("tickets").asList().stream().map(value -> value.getAsJsonObject())
                .filter(ticket -> !"READY".equals(ticket.getAsJsonObject("order").get("status").getAsString()))
                .forEach(ticket -> orders.getChildren().add(row(ticket)));
        var nextCursor = page.get("nextCursor");
        cursor = nextCursor.isJsonNull() ? null : nextCursor.getAsString();
        next.setDisable(cursor == null);
        if (orders.getChildren().isEmpty()) status.setText("No waiting or preparing orders on this page.");
        else status.setText("");
        savedControls = ManagerRefresh.values(orders);
        updateElapsed();
    }

    private void syncTime(JsonObject page) {
        if (page.has("asOf")) {
            serverTime = java.time.Instant.parse(page.get("asOf").getAsString());
            receivedAt = System.nanoTime();
        }
        updateElapsed();
    }

    private void updateElapsed() {
        if (serverTime == null) return;
        var at = serverTime.plusNanos(Math.max(0, System.nanoTime() - receivedAt));
        timers.forEach((label, accepted) -> label.setText("Elapsed " +
                com.roseroots.kitchen.components.OperationsTime.elapsed(accepted, at)));
    }

    private VBox row(JsonObject ticket) {
        var order = ticket.getAsJsonObject("order");
        String id = order.get("id").getAsString();
        String reference = order.get("orderNumber").getAsString() + " | " + ticket.get("serviceDestination").getAsString();
        var reason = new TextField();
        reason.setPromptText("Reason for priority change");
        reason.setAccessibleText("Reason for priority change for " + reference);
        boolean rush = "RUSH".equals(ticket.get("priority").getAsString());
        boolean delayed = ticket.get("delayed").getAsBoolean();
        var rushButton = new Button(rush ? "Remove Rush" : "Apply Rush");
        var delayButton = new Button(delayed ? "Remove Delayed" : "Mark Delayed");
        var audit = new Button("Operational audit");
        rushButton.setOnAction(event -> save(order, "rush", !rush, reason.getText()));
        delayButton.setOnAction(event -> save(order, "delayed", !delayed, reason.getText()));
        audit.setOnAction(event -> new com.roseroots.kitchen.components.OrderAuditDialog(getScene().getWindow(), () ->
                java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                    try { return api.orderAudit(id); }
                    catch (Exception error) { throw new java.util.concurrent.CompletionException(error); }
                })).show());
        var heading = wrap(reference);
        heading.getStyleClass().add("catalog-emphasis");
        var elapsed = wrap("");
        var accepted = java.time.Instant.parse(order.get("acceptedAt").getAsString());
        timers.put(elapsed, accepted);
        var row = new VBox(6, heading, new FlowPane(8, 4,
                wrap(OperationsPresentation.state(order.get("status").getAsString())),
                wrap(rush ? "RUSH" : "Normal priority"), wrap(delayed ? "DELAYED" : "No delayed alert"), elapsed));
        row.getStyleClass().add("operations-record");
        var lines = order.getAsJsonArray("lines");
        boolean packaging = lines.asList().stream().map(entry -> entry.getAsJsonObject().getAsJsonObject("pricing"))
                .anyMatch(price -> price.has("packagedQuantity") && price.get("packagedQuantity").getAsInt() > 0);
        for (var item : lines) {
            var line = item.getAsJsonObject();
            var price = line.getAsJsonObject("pricing");
            String key = line.get("id").getAsString();
            var stations = ticket.getAsJsonObject("stationCodes");
            String station = stations == null || !stations.has(key) ? "Station unavailable"
                    : OperationsPresentation.state(stations.get(key).getAsString());
            String state = line.get("preparationStatus").getAsString();
            int ordered = price.get("quantity").getAsInt();
            var progress = line.get("quantityProgress");
            int outstanding = progress != null && progress.isJsonObject()
                    ? progress.getAsJsonObject().get("outstanding").getAsInt()
                    : java.util.Set.of("READY", "SERVED", "COLLECTED", "CANCELLED").contains(state) ? 0 : ordered;
            int ready = progress != null && progress.isJsonObject()
                    ? progress.getAsJsonObject().get("ready").getAsInt() : state.equals("READY") ? ordered : 0;
            int handedOff = progress != null && progress.isJsonObject()
                    ? progress.getAsJsonObject().has("handedOff")
                            ? progress.getAsJsonObject().get("handedOff").getAsInt() : 0
                    : state.equals("SERVED") || state.equals("COLLECTED") ? ordered : 0;
            String handoff = "DINE_IN".equals(order.get("mode").getAsString()) ? "served" : "collected";
            row.getChildren().add(wrap(ordered + " x " + price.get("name").getAsString() + " | " + station
                    + " | " + OperationsPresentation.state(state) + " | " + ready + " ready | "
                    + handedOff + " " + handoff + " | " + outstanding + " remaining"));
            if (packaging) {
                row.getChildren().add(com.roseroots.kitchen.components.PackagingLabel.label(
                        com.roseroots.kitchen.components.PackagingLabel.split(ordered,
                        price.has("packagedQuantity") ? price.get("packagedQuantity").getAsInt() : 0)));
            }
            var chefs = ticket.getAsJsonArray("chefProgress");
            if (chefs != null) for (var value : chefs) {
                var work = value.getAsJsonObject();
                if (key.equals(work.get("itemId").getAsString())) {
                    row.getChildren().add(wrap("Chef " + work.get("chef").getAsString() + " | "
                            + work.get("quantity").getAsInt() + " "
                            + OperationsPresentation.state(work.get("status").getAsString())));
                }
            }
        }
        row.getChildren().add(new FlowPane(8, 5, reason, rushButton, delayButton, audit));
        return row;
    }

    private static Label wrap(String text) {
        var label = new Label(text);
        label.setWrapText(true);
        return label;
    }

    private void save(JsonObject order, String marker, boolean enabled, String reason) {
        String detail = reason.strip();
        if (detail.isEmpty() || detail.length() > 240) {
            status.setText("Enter a reason of 1–240 characters.");
            return;
        }
        var body = new JsonObject();
        body.addProperty("expectedVersion", order.get("version").getAsLong());
        body.addProperty("reason", detail);
        if (marker.equals("rush")) body.addProperty("priority", enabled ? "RUSH" : "NORMAL");
        else body.addProperty("delayed", enabled);
        run(() -> api.changePriority(order.get("id").getAsString(), marker, body), result -> load(displayedCursor));
    }

    private <T> void run(Callable<T> request, Consumer<T> done) {
        updates.cancel();
        refresh.setDisable(true);
        next.setDisable(true);
        orders.setDisable(true);
        status.setText("Contacting the kitchen service…");
        AdminWorkspace.background(request, (result, error) -> {
            refresh.setDisable(false);
            next.setDisable(cursor == null);
            orders.setDisable(false);
            if (error == null) {
                status.setText("");
                done.accept(result);
            } else if (error instanceof AdminApi.Rejected rejected && (rejected.status == 401 || rejected.status == 403)) {
                expired.run();
            } else {
                status.setText("The request could not be confirmed. Refresh the queue before retrying.");
            }
        });
    }
}
