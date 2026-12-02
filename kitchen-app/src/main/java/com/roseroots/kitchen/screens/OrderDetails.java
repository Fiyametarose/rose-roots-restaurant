package com.roseroots.kitchen.screens;

import com.roseroots.kitchen.components.StaffDialogs;

import com.roseroots.kitchen.components.TicketCard;
import com.roseroots.kitchen.model.Ticket;
import com.roseroots.kitchen.model.Ticket.Status;
import com.roseroots.kitchen.model.Ticket.Type;
import com.roseroots.kitchen.service.KitchenService;
import com.roseroots.kitchen.service.http.SpringBootKitchenService;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextInputDialog;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;

public final class OrderDetails extends VBox {
    private static final DateTimeFormatter SUBMITTED = DateTimeFormatter.ofPattern("MMM d, yyyy · h:mm:ss a xxx", Locale.ENGLISH);
    private final KitchenService service;
    private final Clock clock;
    private final Button backButton = new Button();
    private final VBox content = new VBox(9);
    private final Label elapsed = label("", "elapsed");
    private final FlowPane badges = new FlowPane(6, 4);
    private Ticket ticket;
    private Ticket historical;
    private long selectedTicketId;
    private boolean delayed;

    public OrderDetails(KitchenService service, Clock clock, Runnable back) {
        this.service = service;
        this.clock = clock;
        setSpacing(9);
        backButton.getStyleClass().addAll("filter", "back-to-orders");
        backButton.setOnAction(event -> back.run());
        ScrollPane scroll = new ScrollPane(content);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        VBox.setVgrow(scroll, Priority.ALWAYS);
        getChildren().addAll(backButton, scroll);
    }

    public void open(long ticketId, String backDestination) {
        historical = null;
        selectedTicketId = ticketId;
        backButton.setText("← " + backDestination);
        render(ticketId);
    }

    public void openHistorical(Ticket archived) {
        historical = archived;
        backButton.setText("← History & Sync");
        render(archived.id());
    }

    private void render(long ticketId) {
        ticket = historical == null
                ? service.activeTickets().stream().filter(order -> order.id() == ticketId).findFirst().orElse(null)
                : historical;
        content.getChildren().clear();
        if (ticket == null) {
            content.getChildren().add(label("This order is no longer active.", "empty"));
            return;
        }
        String type = ticket.type() == Type.DINE_IN ? "Dine-in" : "Takeaway · Pack for pickup";
        Label destination = label(ticket.destination() + "  ·  " + type, "detail-destination");
        HBox header = new HBox(10, label(ticket.displayReference(), "ticket-id"), destination);
        header.setAlignment(Pos.CENTER_LEFT);
        FlowPane progress = new FlowPane(7, 4);
        progress.getStyleClass().add("detail-progress");
        for (Status status : Status.LANES) {
            long count = ticket.items().stream().filter(item -> item.status() == status).count();
            Label stage = label(status.label + " · " + count, "detail-stage");
            stage.setAccessibleText(status.label + " items: " + count);
            if (status == ticket.status()) {
                stage.getStyleClass().add("detail-stage-current");
            }
            progress.getChildren().add(stage);
        }
        VBox overview = new VBox(7, header,
                label("Submitted " + SUBMITTED.format(ticket.orderedAt()), "detail-submitted"), badges, progress);
        overview.getStyleClass().add("ticket");
        updateBadges(OffsetDateTime.now(clock));
        tick();

        Label heading = label("Preparation  ·  " + ticket.readyQuantity() + " ready · "
                + ticket.handedOffQuantity() + " handed off · " + ticket.outstandingQuantity() + " outstanding",
                "detail-section");
        content.getChildren().add(overview);
        if (ticket.server() != null && ticket.server().handoff() != null) {
            var handoff = ticket.server().handoff();
            content.getChildren().add(label(handoff.summary() + " · " + SUBMITTED.format(handoff.completedAt()), "metadata"));
        }
        if (ticket.server() != null && !ticket.server().visitAllergy().isBlank()) {
            content.getChildren().add(label("Visit allergy: " + ticket.server().visitAllergy(), "allergen"));
        }
        content.getChildren().add(heading);
        for (var item : ticket.items()) {
            var remote = service instanceof SpringBootKitchenService rest ? rest : null;
            var staff = remote == null ? null : remote.signedInStaff();
            boolean owner = staff != null && staff.id().equals(item.server().chefId());
            boolean offDuty = item.server() != null && Boolean.FALSE.equals(item.server().chefOnDuty());
            var row = TicketCard.itemRow(item, ticket.hasPackagingPreference(), historical == null && service.writesAvailable()
                    && (service.local() || owner && !offDuty) ? selected -> {
                service.advanceItem(ticketId, selected);
                if (service.local()) {
                    render(ticketId);
                }
            } : null);
            if (remote != null && item.server() != null) {
                String chef = item.server().chefName();
                var quantities = item.server().quantityProgress();
                boolean quantityActions = chef == null && (quantities != null || item.quantity() > 1);
                if (quantities == null) {
                    row.getChildren().add(label("Responsible Chef: " + (chef == null ? "Unassigned" : chef), "metadata"));
                } else {
                    row.getChildren().add(label(item.quantity() + " ordered · " + quantities.allocated() + " allocated · "
                            + quantities.available() + " available · " + quantities.ready() + " ready · "
                            + quantities.handedOff() + " handed off · "
                            + quantities.outstanding() + " remaining", "metadata"));
                }
                if (historical == null && offDuty && (item.status() == Status.RECEIVED || item.status() == Status.PREPARING)) {
                    row.getChildren().add(label("Responsible Chef unavailable. Supervisor reassignment is needed.", "item-note"));
                }
                if (staff != null && !staff.role().equals("WAITER")) {
                    var actions = new FlowPane(6, 5);
                    var history = new Button("Preparation history");
                    history.setOnAction(event -> showHistory(remote, item, this));
                    actions.getChildren().add(history);
                    if (historical == null && ticket.server().pickupProofRequired() && staff.role().equals("CHEF")
                            && item.status() == Status.RECEIVED && item.server().cleared()) {
                        var decline = new Button("Decline unavailable item");
                        decline.setDisable(!remote.canPrepare(item));
                        decline.setOnAction(event -> {
                            var prompt = new javafx.scene.control.TextInputDialog();
                            prompt.initOwner(getScene().getWindow());
                            prompt.setTitle("Decline paid Takeaway item");
                            prompt.setHeaderText(item.name() + " | The paid amount for this item will be owed back.");
                            prompt.setContentText("Reason");
                            com.roseroots.kitchen.components.StaffDialogs.theme(prompt);
                            prompt.showAndWait().map(String::strip).filter(value -> !value.isEmpty())
                                    .ifPresent(value -> remote.rejectUnavailableTakeaway(ticket, item, value));
                        });
                        actions.getChildren().add(decline);
                    }
                    if (historical == null && quantityActions && item.actionable() && staff.role().equals("CHEF")) {
                        int available = quantities == null ? item.quantity() : quantities.available();
                        if (available > 0) {
                            var units = new javafx.scene.control.Spinner<Integer>(1, available, 1);
                            units.setAccessibleText("Quantity to claim for " + item.name());
                            units.setPrefWidth(80);
                            var claim = new Button("Claim units");
                            claim.setDisable(!remote.canPrepare(item));
                            claim.setOnAction(event -> {
                                claim.setDisable(true);
                                remote.claimQuantity(item, units.getValue());
                            });
                            actions.getChildren().addAll(units, claim);
                        }
                    }
                    if (quantities != null && (staff.role().equals("CHEF") || staff.role().equals("SUPERVISOR"))) {
                        var view = new Button(staff.role().equals("CHEF") ? "My allocations" : "Chef allocations");
                        view.setOnAction(event -> showAllocations(remote, item));
                        actions.getChildren().add(view);
                    }
                    if (!quantityActions && historical == null && item.status() == Status.RECEIVED && staff.role().equals("CHEF")
                            && (owner || chef == null && item.server().cleared())) {
                        var claim = new Button(owner ? "Release item" : "Claim Item");
                        claim.setDisable(!remote.writesAvailable() || !owner && item.station() == null);
                        claim.setOnAction(event -> remote.ownership(item, owner ? "RELEASED" : "CLAIMED", null, null));
                        actions.getChildren().add(claim);
                    }
                    if (!quantityActions && historical == null && staff.role().equals("SUPERVISOR")
                            && item.server().cleared()
                            && (item.status() == Status.RECEIVED || item.status() == Status.PREPARING)) {
                        var reassign = new Button("Reassign item");
                        reassign.setDisable(!remote.writesAvailable() || item.station() == null);
                        reassign.setOnAction(event -> reassign(remote, item));
                        actions.getChildren().add(reassign);
                    }
                    row.getChildren().add(actions);
                }
            }
            if (historical == null && item.server() != null && item.status() == Status.RECEIVED
                    && item.server().allergyReviewStatus().equals("PENDING_ALLERGY_REVIEW")) {
                Button approve = new Button("Approve preparation");
                Button decline = new Button("Decline item");
                boolean canReview = staff != null && staff.allergyReviewer();
                approve.setDisable(!canReview);
                decline.setDisable(!canReview);
                approve.setOnAction(event -> promptReview(ticketId, item, true));
                decline.setOnAction(event -> promptReview(ticketId, item, false));
                row.getChildren().add(new HBox(8, approve, decline));
            }
            row.getStyleClass().add("detail-item");
            content.getChildren().add(row);
        }
    }

    static void showHistory(SpringBootKitchenService remote, Ticket.Item item, javafx.scene.Node owner) {
        var requestedBy = remote.signedInStaff();
        remote.preparationDetails(item, false).whenComplete((result, error) -> javafx.application.Platform.runLater(() -> {
            if (requestedBy != remote.signedInStaff() || owner.getScene() == null) return;
            var entries = new VBox(8);
            if (error != null) entries.getChildren().add(label("Preparation history could not be loaded.", "metadata"));
            else for (var element : result.getAsJsonArray("events")) {
                var entry = element.getAsJsonObject();
                String reason = value(entry, "reason", "");
                String action = switch (value(entry, "action", "")) {
                    case "CLAIMED" -> "Claimed";
                    case "STARTED" -> "Started preparation";
                    case "READY" -> "Marked ready";
                    case "RELEASED" -> "Released";
                    case "REASSIGNED" -> "Transferred";
                    default -> value(entry, "action", "Update");
                };
                String quantity = value(entry, "quantity", "");
                String units = quantity.isEmpty() ? "" : " " + quantity + ("1".equals(quantity) ? " unit" : " units");
                String time = value(entry, "occurredAt", "");
                String timestamp = time.isEmpty() ? "" : SUBMITTED.format(
                        java.time.Instant.parse(time).atZone(java.time.ZoneId.systemDefault()));
                String previousStatus = value(entry, "previousStatus", "");
                String nextStatus = value(entry, "nextStatus", "");
                String previousChef = value(entry, "previousChef", "Unassigned");
                String nextChef = value(entry, "nextChef", "Unassigned");
                String transitions = (previousStatus.isEmpty() || nextStatus.isEmpty() ? ""
                        : "\nStatus: " + previousStatus + " to " + nextStatus)
                        + (previousChef.equals(nextChef) ? "" : "\nChef: " + previousChef + " to " + nextChef);
                entries.getChildren().add(label(action + units + " | " + value(entry, "actor", "Unknown")
                        + "\n" + timestamp + " | v" + value(entry, "version", "") + transitions
                        + (reason.isEmpty() ? "" : "\n" + reason), "prep-audit-entry"));
            }
            if (entries.getChildren().isEmpty()) entries.getChildren().add(label("No preparation history recorded.", "metadata"));
            var dialog = new javafx.scene.control.Dialog<Void>();
            dialog.initOwner(owner.getScene().getWindow());
            dialog.setTitle("Preparation history");
            var scroll = new ScrollPane(entries);
            scroll.setFitToWidth(true);
            scroll.setPrefViewportWidth(500);
            scroll.setPrefViewportHeight(275);
            dialog.getDialogPane().setContent(scroll);
            dialog.getDialogPane().getButtonTypes().add(javafx.scene.control.ButtonType.CLOSE);
            Runnable unsubscribe = remote.onOrdersChanged(() -> {
                if (requestedBy != remote.signedInStaff()) dialog.close();
            });
            dialog.setOnHidden(event -> unsubscribe.run());
            StaffDialogs.theme(dialog);
            dialog.show();
        }));
    }

    private record ChefChoice(java.util.UUID id, String username) {
        @Override public String toString() { return username; }
    }

    private void showAllocations(SpringBootKitchenService remote, Ticket.Item item) {
        var staff = remote.signedInStaff();
        remote.allocations(item).whenComplete((response, failure) -> javafx.application.Platform.runLater(() -> {
            if (staff == null || staff != remote.signedInStaff() || getScene() == null) return;
            var dialog = new javafx.scene.control.Dialog<javafx.scene.control.ButtonType>();
            dialog.initOwner(getScene().getWindow());
            dialog.setTitle("Preparation allocations");
            dialog.setHeaderText(item.name());
            var panel = new VBox(8);
            var scroll = new ScrollPane(panel);
            scroll.setFitToWidth(true);
            scroll.setPrefViewportHeight(210);
            dialog.getDialogPane().setContent(scroll);
            dialog.getDialogPane().getButtonTypes().add(javafx.scene.control.ButtonType.CLOSE);
            if (failure != null) panel.getChildren().add(label("Could not load allocations. Check the connection and try again.", "item-note"));
            else for (var element : response.getAsJsonArray("allocations")) {
                var allocation = element.getAsJsonObject();
                String allocationId = allocation.get("id").getAsString();
                String status = allocation.get("status").getAsString();
                long version = allocation.get("version").getAsLong();
                var row = new FlowPane(8, 6);
                row.getChildren().add(label(allocation.get("quantity").getAsInt() + " units · " + status, "metadata"));
                if (staff.role().equals("SUPERVISOR")) {
                    row.getChildren().add(label(value(allocation, "chefName", "Unknown Chef"), "metadata"));
                    if ((status.equals("CLAIMED") || status.equals("PREPARING"))
                            && !allocation.get("onDuty").getAsBoolean()) {
                        row.getChildren().add(label("Chef off duty. Reassignment needed.", "item-note"));
                    }
                }
                if (historical == null && staff.role().equals("SUPERVISOR")
                        && (status.equals("CLAIMED") || status.equals("PREPARING"))) {
                    var reassign = new Button("Reassign units");
                    reassign.setOnAction(event -> {
                        dialog.close();
                        reassign(remote, item, allocationId, version);
                    });
                    row.getChildren().add(reassign);
                } else if (historical == null && staff.role().equals("CHEF")) {
                    if (status.equals("CLAIMED")) {
                        if (remote.qualifiedForPreparation(item)) row.getChildren().add(allocationAction("Start preparing", "STARTED",
                                dialog, remote, item, allocationId, version));
                        row.getChildren().add(allocationAction("Release units", "RELEASED", dialog, remote, item, allocationId, version));
                    } else if (status.equals("PREPARING") && remote.qualifiedForPreparation(item)) {
                        row.getChildren().add(allocationAction("Mark units ready", "READY", dialog, remote, item, allocationId, version));
                    }
                }
                panel.getChildren().add(row);
            }
            if (panel.getChildren().isEmpty()) panel.getChildren().add(label("No allocations to display.", "metadata"));
            StaffDialogs.theme(dialog);
            dialog.show();
        }));
    }

    private static Button allocationAction(String title, String action, javafx.scene.control.Dialog<?> dialog,
                                           SpringBootKitchenService remote, Ticket.Item item, String id, long version) {
        var button = new Button(title);
        button.setOnAction(event -> {
            dialog.close();
            remote.updateAllocation(item, id, version, action, null, null);
        });
        return button;
    }

    private void reassign(SpringBootKitchenService remote, Ticket.Item item) {
        reassign(remote, item, null, 0);
    }

    private void reassign(SpringBootKitchenService remote, Ticket.Item item, String allocationId, long version) {
        var requestedBy = remote.signedInStaff();
        remote.preparationDetails(item, true).whenComplete((result, error) -> javafx.application.Platform.runLater(() -> {
            if (requestedBy != remote.signedInStaff() || getScene() == null) return;
            var chef = new javafx.scene.control.ComboBox<ChefChoice>();
            if (error == null) for (var element : result.getAsJsonArray("chefs")) {
                var record = element.getAsJsonObject();
                chef.getItems().add(new ChefChoice(java.util.UUID.fromString(value(record, "id", "")), value(record, "username", "")));
            }
            if (chef.getItems().isEmpty()) {
                var alert = new javafx.scene.control.Alert(javafx.scene.control.Alert.AlertType.INFORMATION,
                        error == null ? "No other eligible Chef is available for this station."
                                : "Check the connection, then select Reassign item again.");
                alert.initOwner(getScene().getWindow());
                alert.setTitle("Chef reassignment");
                alert.setHeaderText(error == null ? "No eligible Chef available" : "Could not load eligible Chefs");
                StaffDialogs.theme(alert);
                alert.show();
                return;
            }
            chef.setPromptText("Choose an eligible Chef");
            var reason = new javafx.scene.control.TextField();
            reason.setPromptText("Reason for reassignment");
            var dialog = new javafx.scene.control.Dialog<javafx.scene.control.ButtonType>();
            dialog.initOwner(getScene().getWindow());
            dialog.setTitle("Reassign item");
            dialog.setHeaderText("Choose a Chef and record the reason");
            dialog.getDialogPane().setContent(new VBox(8, chef, reason));
            dialog.getDialogPane().getButtonTypes().addAll(javafx.scene.control.ButtonType.OK, javafx.scene.control.ButtonType.CANCEL);
            ((Button) dialog.getDialogPane().lookupButton(javafx.scene.control.ButtonType.OK)).setText("Reassign");
            dialog.getDialogPane().lookupButton(javafx.scene.control.ButtonType.OK).disableProperty().bind(
                    javafx.beans.binding.Bindings.createBooleanBinding(() -> chef.getValue() == null
                            || reason.getText().isBlank() || reason.getText().length() > 240, chef.valueProperty(), reason.textProperty()));
            StaffDialogs.theme(dialog);
            if (dialog.showAndWait().orElse(null) == javafx.scene.control.ButtonType.OK && requestedBy == remote.signedInStaff()) {
                if (allocationId == null) remote.ownership(item, "REASSIGNED", chef.getValue().id(), reason.getText().strip());
                else remote.updateAllocation(item, allocationId, version, "REASSIGNED", chef.getValue().id(), reason.getText().strip());
            }
        }));
    }

    private static String value(com.google.gson.JsonObject entry, String field, String fallback) {
        var element = entry.get(field);
        return element == null || element.isJsonNull() ? fallback : element.getAsString();
    }

    private void promptReview(long ticketId, Ticket.Item item, boolean approve) {
        if (service instanceof SpringBootKitchenService remote) {
            com.roseroots.kitchen.components.ChefReviewDialog.show(getScene().getWindow(), remote, ticketId, item, approve);
        }
    }

    public void refresh() {
        render(selectedTicketId);
    }

    public void tick() {
        if (ticket != null) {
            OffsetDateTime now = OffsetDateTime.now(clock);
            elapsed.setText("Elapsed " + TicketCard.elapsedText(ticket, now));
            if (delayed != ticket.delayedAt(now)) {
                updateBadges(now);
            }
        }
    }

    private void updateBadges(OffsetDateTime now) {
        delayed = ticket.delayedAt(now);
        badges.getChildren().setAll(label("Order: " + ticket.status().label, "normal"), elapsed);
        if (ticket.rush()) {
            badges.getChildren().add(label("RUSH", "rush"));
        }
        if (delayed) {
            badges.getChildren().add(label("DELAYED", "delayed"));
        }
    }

    private static Label label(String text, String style) {
        Label label = new Label(text);
        label.setWrapText(true);
        label.getStyleClass().add(style);
        return label;
    }
}
