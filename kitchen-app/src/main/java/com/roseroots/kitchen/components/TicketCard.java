package com.roseroots.kitchen.components;

import com.roseroots.kitchen.model.KitchenBoard.Card;
import com.roseroots.kitchen.model.Ticket;
import com.roseroots.kitchen.model.Ticket.Item;
import com.roseroots.kitchen.model.Ticket.Status;
import com.roseroots.kitchen.model.Ticket.Type;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.function.Consumer;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;

public final class TicketCard extends VBox {
    private static final DateTimeFormatter ORDERED = DateTimeFormatter.ofPattern("h:mm:ss a", Locale.ENGLISH);
    private final Ticket ticket;
    private final boolean delayed;
    private final java.util.Map<Long, VBox> itemRows = new java.util.HashMap<>();
    private final Label elapsed = label("", "elapsed");

    public TicketCard(Card entry, OffsetDateTime now, Consumer<Status> advance, Consumer<Item> advanceItem,
                      Runnable openDetails) {
        ticket = entry.ticket();
        delayed = ticket.delayedAt(now);
        setSpacing(6);
        getStyleClass().add("ticket");
        Label id = label(ticket.displayReference(), "ticket-id");
        if (ticket.server() != null) {
            id.setMaxWidth(190);
        }
        FlowPane heading = new FlowPane(6, 3, id, label(ticket.destination(), "destination"));
        Button details = new Button("Details");
        details.getStyleClass().addAll("item-action", "view-details");
        details.setAccessibleText("View details for " + ticket.displayReference());
        details.setOnAction(event -> openDetails.run());
        if (openDetails != null) heading.getChildren().add(details);
        heading.setAlignment(Pos.CENTER_LEFT);
        String type = ticket.type() == Type.DINE_IN ? "Dine-in" : "Takeaway · Pack for pickup";
        FlowPane badges = new FlowPane(5, 3, priorityBadges(ticket, delayed), elapsed);
        getChildren().addAll(heading, badges,
                label(type + "  ·  Ordered " + ORDERED.format(ticket.orderedAt()), "metadata"));
        var activeItems = entry.items().stream().filter(item -> item.status() != Status.CANCELLED).toList();
        for (Item item : activeItems) {
            VBox row = itemRow(item, entry.quantity(item), entry.lane() == null ? item.status() : entry.lane(),
                    ticket.hasPackagingPreference(), advance == null || ticket.items().size() > 1 ? advanceItem : null);
            itemRows.put(item.id(), row);
            getChildren().add(row);
        }
        if (entry.lane() == Status.READY || entry.lane() == null
                && activeItems.stream().allMatch(item -> item.status() == Status.READY)) {
            String ready = ticket.status() != Status.READY ? "Portions ready for handoff"
                    : ticket.type() == Type.DINE_IN ? "Ready for table service" : "Ready for collection";
            getChildren().add(label(ready, "ready-note"));
        } else if (advance != null) {
            FlowPane actions = new FlowPane(6, 4);
            for (Status expected : new Status[]{Status.RECEIVED, Status.PREPARING}) {
                if (activeItems.stream().anyMatch(item -> item.status() == expected)) {
                    String scope = entry.station() == null ? "ticket" : "station";
                    String text = expected == Status.RECEIVED
                            ? "Start all new " + scope + " items" : "Mark preparing " + scope + " items ready";
                    Button action = new Button(text);
                    action.setWrapText(true);
                    action.getStyleClass().add(expected == Status.RECEIVED ? "start" : "mark-ready");
                    action.setTooltip(new Tooltip(
                            "Updates only eligible " + scope + " items for " + ticket.displayReference()
                                    + (entry.station() == null ? "" : " at " + entry.station().label)));
                    action.setOnAction(event -> advance.accept(expected));
                    actions.getChildren().add(action);
                }
            }
            getChildren().add(actions);
        }
        updateElapsed(now);
    }

    public void showPreparationActions(Card entry, com.roseroots.kitchen.service.http.SpringBootKitchenService service,
            java.util.Map<Long, java.util.concurrent.CompletableFuture<com.google.gson.JsonObject>> allocationReads) {
        var chef = service.signedInStaff();
        if (chef == null || !"CHEF".equals(chef.role())) return;
        getStyleClass().add("chef-ticket");
        for (Item item : entry.items()) {
            if (item.status() == Status.CANCELLED || item.server() == null) continue;
            VBox row = itemRows.get(item.id());
            var data = item.server();
            if ("PENDING_ALLERGY_REVIEW".equals(data.allergyReviewStatus()) && item.status() == Status.RECEIVED) {
                row.getChildren().add(label(item.quantity() + " units held for a whole-line Chef review.", "allergen"));
                if (chef.allergyReviewer()) {
                    var review = new FlowPane(6, 4);
                    var approve = chefAction("Approve preparation", item, () ->
                            ChefReviewDialog.show(row.getScene().getWindow(), service, ticket.id(), item, true));
                    var decline = chefAction("Decline item", item, () ->
                            ChefReviewDialog.show(row.getScene().getWindow(), service, ticket.id(), item, false));
                    review.getChildren().addAll(approve, decline);
                    row.getChildren().add(review);
                }
                continue;
            }
            var progress = data.quantityProgress();
            boolean quantityBased = progress != null || item.quantity() > 1 && data.chefId() == null;
            if (quantityBased) {
                int allocated = progress == null ? 0 : progress.allocated();
                int available = progress == null ? item.quantity() : progress.available();
                int ready = progress == null ? 0 : progress.ready();
                int handedOff = progress == null ? 0 : progress.handedOff();
                row.getChildren().add(label(item.quantity() + " ordered | " + allocated + " allocated | "
                        + available + " unclaimed | " + ready + " ready | " + handedOff + " handed off", "metadata"));
                var actions = new FlowPane(6, 4);
                row.getChildren().add(actions);
                if (entry.lane() == Status.RECEIVED && item.actionable() && available > 0 && service.canPrepare(item)) {
                    actions.getChildren().add(chefAction("Claim units", item, () ->
                            claim(row, service, item, allocated, available)));
                }
                if (progress != null && (item.actionable() || entry.lane() == Status.READY)) {
                    allocationReads.computeIfAbsent(item.id(), ignored -> service.allocations(item)).whenComplete((result, failure) -> javafx.application.Platform.runLater(() -> {
                        if (row.getScene() == null || chef != service.signedInStaff()) return;
                        if (failure != null) {
                            row.getChildren().add(label("Could not load your allocations. Open Details to retry.", "metadata"));
                            return;
                        }
                        for (var element : result.getAsJsonArray("allocations")) {
                            var allocation = element.getAsJsonObject();
                            if (!chef.id().toString().equals(allocation.get("chefId").getAsString())) continue;
                            String status = allocation.get("status").getAsString();
                            String laneStatus = switch (entry.lane()) {
                                case RECEIVED -> "CLAIMED";
                                case PREPARING -> "PREPARING";
                                case READY -> "READY";
                                default -> "";
                            };
                            if (!laneStatus.equals(status)) continue;
                            int units = allocation.get("quantity").getAsInt();
                            var own = new VBox(4, label("You | " + units + " " + status.toLowerCase(Locale.ROOT), "metadata"));
                            if ("CLAIMED".equals(status)) {
                                var actionRow = new HBox(6);
                                if (service.canPrepare(item)) {
                                    var start = allocationAction(service, item, allocation, "Start preparing", "STARTED");
                                    start.getStyleClass().add("allocation-primary");
                                    actionRow.getChildren().add(start);
                                }
                                if (service.writesAvailable()) actionRow.getChildren().add(allocationAction(
                                        service, item, allocation, "Release units", "RELEASED"));
                                if (!actionRow.getChildren().isEmpty()) own.getChildren().add(actionRow);
                            } else if ("PREPARING".equals(status) && service.canPrepare(item)) {
                                own.getChildren().add(allocationAction(service, item, allocation, "Mark ready", "READY"));
                            }
                            row.getChildren().add(own);
                        }
                    }));
                }
                continue;
            }
            row.getChildren().add(label(item.status().label + " | Chef: "
                    + (data.chefName() == null ? "Unassigned" : data.chefName()), "metadata"));
            if (!item.actionable()) continue;
            boolean unassigned = data.chefId() == null && item.status() == Status.RECEIVED;
            boolean owner = chef.id().equals(data.chefId());
            var actions = new FlowPane(6, 4);
            if (service.canPrepare(item) && (unassigned || owner)) {
                String action = unassigned ? "Claim item" : item.status() == Status.RECEIVED ? "Start preparing" : "Mark ready";
                actions.getChildren().add(chefAction(action, item, () -> {
                    if (unassigned) service.ownership(item, "CLAIMED", null, null);
                    else service.advanceItem(ticket.id(), item);
                }));
            }
            if (owner && item.status() == Status.RECEIVED && service.writesAvailable()) {
                actions.getChildren().add(chefAction("Release item", item, () ->
                        service.ownership(item, "RELEASED", null, null)));
            }
            row.getChildren().add(actions);
        }
    }

    private static Button allocationAction(com.roseroots.kitchen.service.http.SpringBootKitchenService service,
            Item item, com.google.gson.JsonObject allocation, String text, String action) {
        String id = allocation.get("id").getAsString();
        var button = chefAction(text, item, () -> service.updateAllocation(item, id,
                allocation.get("version").getAsLong(), action, null, null));
        button.setId(button.getId() + "-" + id);
        button.getStyleClass().add("allocation-action");
        button.setWrapText(true);
        button.setMinWidth(0);
        button.setMaxWidth(Double.MAX_VALUE);
        button.setMaxHeight(Double.MAX_VALUE);
        HBox.setHgrow(button, Priority.ALWAYS);
        return button;
    }

    private static Button chefAction(String title, Item item, Runnable action) {
        var button = new Button(title);
        button.getStyleClass().add("item-action");
        button.setAccessibleText(title + ": " + item.name());
        button.setId("chef-action-" + item.id() + "-" + title.toLowerCase(Locale.ROOT).replace(' ', '-'));
        button.setOnAction(event -> action.run());
        return button;
    }

    private static void claim(VBox row, com.roseroots.kitchen.service.http.SpringBootKitchenService service,
                              Item item, int allocated, int available) {
        if (available == 1) {
            service.claimQuantity(item, 1);
            return;
        }
        var actor = service.signedInStaff();
        var dialog = new javafx.scene.control.Dialog<javafx.scene.control.ButtonType>();
        dialog.initOwner(row.getScene().getWindow());
        dialog.setTitle("Claim units");
        dialog.setHeaderText(item.name());
        var quantity = new javafx.scene.control.Spinner<Integer>(1, available, 1);
        quantity.setAccessibleText("Units to claim for " + item.name());
        dialog.getDialogPane().setContent(new VBox(8,
                label("Ordered: " + item.quantity() + " | Allocated: " + allocated
                        + " | Available: " + available, "metadata"), quantity));
        var confirm = new javafx.scene.control.ButtonType("Claim", javafx.scene.control.ButtonBar.ButtonData.OK_DONE);
        dialog.getDialogPane().getButtonTypes().setAll(confirm, javafx.scene.control.ButtonType.CANCEL);
        StaffDialogs.theme(dialog);
        if (dialog.showAndWait().orElse(null) == confirm && actor == service.signedInStaff()) {
            service.claimQuantity(item, quantity.getValue());
        }
    }

    public static HBox priorityBadges(Ticket ticket, boolean delayed) {
        HBox badges = new HBox(5);
        if (ticket.rush()) {
            badges.getChildren().add(label("RUSH", "rush"));
        }
        if (delayed) {
            badges.getChildren().add(label("DELAYED", "delayed"));
        }
        if (badges.getChildren().isEmpty()) {
            badges.getChildren().add(label("Normal", "normal"));
        }
        return badges;
    }

    public static VBox itemRow(Item item, boolean packaging, Consumer<Item> advance) {
        return itemRow(item, item.quantity(), item.status(), packaging, advance);
    }

    private static VBox itemRow(Item item, int quantity, Status lane, boolean packaging, Consumer<Item> advance) {
        Label name = label(quantity + " × " + item.name(), "item-name");
        name.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(name, Priority.ALWAYS);
        HBox row = new HBox(5, name);
        row.setAlignment(Pos.CENTER_LEFT);
        String preparation = lane.label;
        if (lane == Status.RECEIVED && item.server() != null) {
            if (!item.server().cleared()) preparation = "Allergy hold";
            else if (item.server().chefName() != null) preparation = "Claimed by " + item.server().chefName();
        }
        VBox details = new VBox(2, row, label((item.station() == null ? "Station unavailable" : item.station().label)
                + "  ·  " + preparation, "metadata"));
        if (packaging) {
            String context = quantity != item.quantity() ? "Whole line (" + item.quantity() + "): " : "";
            details.getChildren().add(PackagingLabel.label(context + PackagingLabel.split(item.quantity(), item.packagedQuantity())));
        }
        if (!item.options().isBlank()) {
            details.getChildren().add(label("Options: " + item.options(), "item-note"));
        }
        if (!item.instructions().isBlank()) {
            details.getChildren().add(label("Customer note: " + item.instructions(), "customer-note"));
        }
        if (!item.allergens().isBlank()) {
            details.getChildren().add(label("Allergen: " + item.allergens(), "allergen"));
        }
        if (!item.crossContact().isBlank()) {
            details.getChildren().add(label("Cross-contact: " + item.crossContact(), "allergen"));
        }
        if (item.actionable() && advance != null) {
            String action = item.status() == Status.RECEIVED ? "Start item" : "Mark item ready";
            Button button = new Button(action);
            button.setAccessibleText(action + ": " + item.name());
            button.getStyleClass().addAll("item-action", item.status() == Status.RECEIVED ? "item-start" : "item-ready");
            button.setOnAction(event -> advance.accept(item));
            row.getChildren().add(button);
        }
        if (item.server() != null && !item.server().cleared()) {
            details.getChildren().add(label("DECLINED".equals(item.server().allergyReviewStatus())
                    ? "Declined — Allergy Safety. Do not prepare or hand off."
                    : switch (item.server().allergyReviewStatus()) {
                        case "PENDING_ALLERGY_REVIEW" -> "On hold for Chef allergy review. Do not prepare.";
                        case "CLARIFICATION_REQUESTED" -> "Allergy clarification requested. Do not prepare.";
                        case "DEFERRED" -> "Allergy decision deferred. Do not prepare.";
                        default -> "Allergy risk unresolved. Do not prepare.";
                    }, "allergen"));
        }
        details.getStyleClass().add("item-row");
        return details;
    }

    public boolean delayChanged(OffsetDateTime now) {
        return delayed != ticket.delayedAt(now);
    }

    public void updateElapsed(OffsetDateTime now) {
        String age = "Elapsed " + elapsedText(ticket, now);
        elapsed.setText(age);
        elapsed.setAccessibleText(age);
    }

    public static String elapsedText(Ticket ticket, OffsetDateTime now) {
        long seconds = Math.max(0, Duration.between(ticket.orderedAt(), now).toSeconds());
        if (seconds >= 86400) return (seconds / 86400) + "d " + (seconds % 86400 / 3600) + "h";
        if (seconds >= 3600) return (seconds / 3600) + "h " + (seconds % 3600 / 60) + "m";
        return String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60);
    }

    private static Label label(String text, String style) {
        Label label = new Label(text);
        label.setWrapText(true);
        label.getStyleClass().add(style);
        return label;
    }
}
