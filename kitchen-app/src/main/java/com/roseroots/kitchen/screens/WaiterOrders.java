package com.roseroots.kitchen.screens;

import com.roseroots.kitchen.model.Ticket;
import com.roseroots.kitchen.model.Ticket.Status;
import com.roseroots.kitchen.service.http.SpringBootKitchenService;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TitledPane;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;

final class WaiterOrders extends VBox {
    private enum Service {
        ALL("All service types"), DINE_IN("Dine-in"), TAKEAWAY("Takeaway");

        private final String label;
        Service(String label) { this.label = label; }
        @Override public String toString() { return label; }
    }

    private final SpringBootKitchenService service;
    private final ComboBox<Service> filter = new ComboBox<>();
    private final Label counts = label("", "metadata");
    private final VBox active = new VBox(8);
    private final VBox recent = new VBox(8);
    private final Map<Long, Card> cards = new HashMap<>();
    private static final java.time.format.DateTimeFormatter HANDOFF_TIME =
            java.time.format.DateTimeFormatter.ofPattern("HH:mm z").withZone(java.time.ZoneId.systemDefault());
    private SpringBootKitchenService.StaffSession staff;

    WaiterOrders(SpringBootKitchenService service) {
        super(9);
        this.service = service;
        filter.getItems().setAll(Service.values());
        filter.setValue(Service.ALL);
        filter.setAccessibleText("Filter orders by service type");
        filter.setOnAction(event -> refresh());
        var controls = new FlowPane(10, 6, filter, counts);
        var groups = new VBox(12, label("Active orders", "detail-section"), active,
                label("Recent service, pickup and cancellations", "detail-section"), recent);
        var scroll = new ScrollPane(groups);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        VBox.setVgrow(scroll, Priority.ALWAYS);
        getChildren().addAll(controls, scroll);
        var clock = new Timeline(new KeyFrame(javafx.util.Duration.seconds(1),
                event -> cards.values().forEach(Card::updateElapsed)));
        clock.setCycleCount(Timeline.INDEFINITE);
        sceneProperty().addListener((observable, oldScene, scene) -> {
            if (scene == null) clock.stop();
            else clock.play();
        });
    }

    void refresh() {
        if (staff != service.signedInStaff()) {
            staff = service.signedInStaff();
            cards.clear();
        }
        var open = service.activeTickets().stream()
                .sorted(Comparator.comparing(Ticket::orderedAt)).toList();
        var completed = service.recentWaiterOrders().stream()
                .sorted(Comparator.comparing(WaiterOrders::recentTime).reversed()).toList();
        var visible = new java.util.HashSet<Long>();
        open.forEach(ticket -> visible.add(ticket.id()));
        completed.forEach(ticket -> visible.add(ticket.id()));
        cards.keySet().retainAll(visible);
        counts.setText(open.stream().filter(ticket -> ticket.status() == Status.READY).count()
                + " ready · " + open.size() + " active");
        display(active, open, "No active orders match this service filter.");
        display(recent, completed, "No recent orders match this service filter.");
    }

    private void display(VBox container, List<Ticket> tickets, String empty) {
        var selected = filter.getValue();
        List<Node> nodes = tickets.stream().filter(ticket -> selected == Service.ALL
                        || ticket.type().name().equals(selected.name()))
                .map(ticket -> {
                    var card = cards.computeIfAbsent(ticket.id(), ignored -> new Card());
                    card.show(ticket);
                    return (Node) card;
                }).toList();
        var children = container.getChildren();
        if (nodes.isEmpty()) {
            children.removeIf(Card.class::isInstance);
            if (children.isEmpty()) children.add(label(empty, "empty"));
            return;
        }
        children.removeIf(node -> !nodes.contains(node));
        for (int index = 0; index < nodes.size(); index++) {
            Node expected = nodes.get(index);
            if (index < children.size() && children.get(index) == expected) continue;
            children.remove(expected);
            children.add(index, expected);
        }
    }

    private static Instant recentTime(Ticket ticket) {
        var handoff = ticket.server().handoff();
        return handoff == null ? ticket.orderedAt().toInstant() : handoff.completedAt().toInstant();
    }

    private final class Card extends VBox {
        private final Label reference = label("", "destination");
        private final Label status = label("", "detail-stage");
        private final Label elapsed = label("", "metadata");
        private final Label summary = label("", "metadata");
        private final Label dishes = label("", "item-name");
        private final Label packaging = com.roseroots.kitchen.components.PackagingLabel.label("");
        private final VBox lines = new VBox(4);
        private final TitledPane details = new TitledPane("Item details", lines);
        private final Button confirm = new Button();
        private Ticket shown;

        Card() {
            super(5);
            getStyleClass().add("ticket");
            details.getStyleClass().add("waiter-item-details");
            details.setAnimated(false);
            details.setExpanded(false);
            confirm.setOnAction(event -> confirm(shown));
            getChildren().addAll(reference, new FlowPane(8, 4, status, elapsed),
                    dishes, packaging, summary, details, confirm);
        }

        void show(Ticket ticket) {
            if (ticket.equals(shown)) return;
            shown = ticket;
            reference.setText(ticket.displayReference() + " · " + ticket.destination());
            var eligible = ticket.items().stream().filter(item -> item.status() != Status.CANCELLED).toList();
            int ready = eligible.stream().mapToInt(WaiterOrders::prepared).sum();
            int handedOff = eligible.stream().mapToInt(Ticket.Item::handedOffQuantity).sum();
            status.setText(ready > 0 && ticket.status() != Status.READY ? "Partially ready"
                    : handedOff > 0 && ticket.outstandingQuantity() > 0
                            ? ticket.type() == Ticket.Type.DINE_IN ? "Partially served" : "Partially collected"
                            : ticket.server().pickupProofRequired() && ticket.status() == Status.READY
                                    ? "TAKEAWAY | READY FOR COLLECTION" : state(ticket.status()));
            if (ticket.status() == Status.READY && !status.getStyleClass().contains("detail-stage-current")) {
                status.getStyleClass().add("detail-stage-current");
            } else if (ticket.status() != Status.READY) status.getStyleClass().remove("detail-stage-current");
            dishes.setText(ticket.items().stream().limit(3).map(WaiterOrders::shortItem)
                    .collect(Collectors.joining(" · "))
                    + (ticket.items().size() > 3 ? " · +" + (ticket.items().size() - 3) + " more" : ""));
            packaging.setVisible(ticket.hasPackagingPreference());
            packaging.setManaged(packaging.isVisible());
            packaging.setText(packaging.isVisible() ? com.roseroots.kitchen.components.PackagingLabel.plan(ticket) : "");
            int excluded = ticket.items().stream().filter(item -> item.status() == Status.CANCELLED)
                    .mapToInt(Ticket.Item::quantity).sum();
            summary.setText(ready + " ready · " + handedOff + (ticket.type() == Ticket.Type.DINE_IN
                    ? " served · " : " collected · ") + ticket.outstandingQuantity() + " outstanding"
                    + (excluded == 0 ? "" : " · " + excluded + " excluded from handoff"));
            details.setText("Item details for " + ticket.displayReference());
            lines.getChildren().setAll(ticket.items().stream().map(item -> label(line(ticket, item), "item-name")).toList());
            confirm.setText(ticket.type() == Ticket.Type.DINE_IN ? "Confirm served" : "Confirm collected");
            confirm.setVisible(ticket.readyQuantity() > 0 && (!ticket.server().pickupProofRequired()
                    || ticket.status() == Ticket.Status.READY));
            confirm.setManaged(confirm.isVisible());
            updateElapsed();
        }

        void updateElapsed() {
            if (shown == null) return;
            if (!Status.LANES.contains(shown.status())) {
                var audit = shown.server().handoff();
                elapsed.setText(audit == null ? "" : "Handoff recorded at " + HANDOFF_TIME.format(audit.completedAt()));
                return;
            }
            long seconds = Math.max(0, Duration.between(shown.orderedAt().toInstant(), Instant.now()).toSeconds());
            elapsed.setText("Elapsed " + seconds / 60 + "m " + seconds % 60 + "s");
        }
    }

    private void confirm(Ticket ticket) {
        if (ticket == null) return;
        if (!service.canConfirmHandoff()) {
            HandoffConfirmation.explain(getScene().getWindow(), !service.waiterOnDuty()
                    ? "Start your Waiter shift before confirming handoff."
                    : "Check the connection and wait for the current action to finish.");
            return;
        }
        HandoffConfirmation.show(getScene().getWindow(), ticket, proof -> service.handoff(ticket, proof));
    }

    private static int prepared(Ticket.Item item) {
        return item.readyQuantity();
    }

    private static String shortItem(Ticket.Item item) {
        String review = item.server().allergyReviewStatus();
        String qualifier = "DECLINED".equals(review) ? " (declined — allergy safety)"
                : item.status() == Status.CANCELLED ? " (cancelled)"
                : "PENDING_ALLERGY_REVIEW".equals(review) ? " (on hold)" : "";
        return item.quantity() + " × " + item.name() + qualifier;
    }

    private static String line(Ticket ticket, Ticket.Item item) {
        String safety = item.server().allergyReviewStatus();
        String status = switch (safety) {
            case "DECLINED" -> "Declined — Allergy Safety. Do not hand off.";
            case "PENDING_ALLERGY_REVIEW" -> item.status() == Status.CANCELLED ? "Cancelled" : "On hold for allergy review";
            default -> state(item.status());
        };
        int ready = prepared(item);
        if (item.status() == Status.PREPARING && ready > 0) status = "Partially ready";
        var progress = item.server().quantityProgress();
        int handedOff = item.handedOffQuantity();
        int outstanding = item.outstandingQuantity();
        if (item.status() == Status.RECEIVED && progress != null && progress.allocated() > 0) {
            status += " · " + progress.allocated() + " assigned";
        }
        if (handedOff > 0 && outstanding > 0) {
            status += (ticket.type() == Ticket.Type.DINE_IN ? " · Partially served" : " · Partially collected")
                    + " · " + handedOff + " already handed off";
        }
        return item.quantity() + " × " + item.name()
                + (item.station() == null ? "" : " · " + item.station().label) + " · " + status
                + (item.status() == Status.CANCELLED ? "" : " · " + ready + " ready, "
                    + handedOff + " handed off, " + outstanding + " outstanding");
    }

    private static String state(Status status) {
        return switch (status) {
            case RECEIVED -> "Received · Waiting to start";
            case PREPARING -> "Preparing";
            case READY -> "Ready";
            case SERVED -> "Served";
            case COLLECTED -> "Collected";
            case CANCELLED -> "Cancelled";
        };
    }

    private static Label label(String value, String style) {
        var label = new Label(value);
        label.setWrapText(true);
        label.getStyleClass().add(style);
        return label;
    }
}
