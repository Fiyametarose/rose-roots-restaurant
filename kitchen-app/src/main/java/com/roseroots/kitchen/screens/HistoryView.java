package com.roseroots.kitchen.screens;

import com.roseroots.kitchen.model.HistoryQuery;
import com.roseroots.kitchen.model.OrderCompletion.Status;
import com.roseroots.kitchen.model.Ticket;
import com.roseroots.kitchen.model.Ticket.Type;
import com.roseroots.kitchen.service.KitchenService;
import com.roseroots.kitchen.service.KitchenSync;
import com.roseroots.kitchen.service.http.SpringBootKitchenService;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import javafx.application.Platform;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextField;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;

public final class HistoryView extends VBox {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MMM d · h:mm a", Locale.ENGLISH).withZone(java.time.ZoneId.systemDefault());
    private final KitchenService service;
    private final KitchenSync sync;
    private final TextField search = new TextField();
    private final ComboBox<String> status = new ComboBox<>();
    private final ComboBox<String> type = new ComboBox<>();
    private final Label connection = label("", "connection-state");
    private final Label connectionDetails = label("", "item-note");
    private final Label count = label("", "lane-caption");
    private final VBox cards = new VBox(7);
    private final Label historyStatus = label("", "item-note");
    private final Button reload = new Button("Refresh history");
    private List<Ticket> connectedTickets = List.of();
    private final java.util.function.Consumer<Ticket> inspectOrder;

    public HistoryView(KitchenService service, KitchenSync sync, java.util.function.Consumer<Ticket> inspectOrder) {
        this.service = service;
        this.sync = sync;
        this.inspectOrder = inspectOrder;
        setSpacing(10);
        search.setId("history-search");
        search.setPromptText("Order ID, table, pickup or item");
        search.setPrefColumnCount(22);
        search.setAccessibleText("Search order history");
        search.textProperty().addListener((obs, before, after) -> refresh());
        status.setId("history-status");
        status.setAccessibleText("Order status");
        status.getItems().add("All statuses");
        for (Status value : Status.values()) {
            status.getItems().add(text(value));
        }
        status.getSelectionModel().selectFirst();
        status.setOnAction(event -> refresh());
        type.setId("history-type");
        type.setAccessibleText("Order type");
        type.getItems().addAll("All order types", "Dine-in", "Takeaway");
        type.getSelectionModel().selectFirst();
        type.setOnAction(event -> refresh());
        FlowPane filters = new FlowPane(6, 5, search, status, type);
        filters.getStyleClass().add("ticket-list");
        cards.getStyleClass().add("ticket-list");
        ScrollPane scroll = new ScrollPane(cards);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        VBox.setVgrow(scroll, Priority.ALWAYS);
        boolean connected = service instanceof SpringBootKitchenService;
        VBox history = service.local() || connected ? new VBox(heading("Order history", count), filters, scroll)
                : new VBox(heading("Order history", null), label("Terminal history is unavailable in connected mode.", "empty"));
        if (connected) {
            filters.getChildren().add(reload);
            history.getChildren().add(2, historyStatus);
            reload.setOnAction(event -> loadHistory());
        }
        history.getStyleClass().add("lane");
        history.setMinWidth(0);
        history.setPrefWidth(680);
        HBox.setHgrow(history, Priority.ALWAYS);
        connection.getStyleClass().add("normal");
        VBox details = new VBox(8, connection, connectionDetails);
        details.getStyleClass().add("ticket-list");
        VBox syncPanel = new VBox(heading("Connection status", null), details);
        syncPanel.getStyleClass().add("lane");
        syncPanel.setPrefWidth(300);
        syncPanel.setMinWidth(180);
        syncPanel.setMaxWidth(300);
        syncPanel.setMaxHeight(Region.USE_PREF_SIZE);
        HBox columns = new HBox(10, history, syncPanel);
        VBox.setVgrow(columns, Priority.ALWAYS);
        getChildren().add(columns);
    }

    public void refresh() {
        refreshConnection();
        if (!service.local() && !(service instanceof SpringBootKitchenService)) {
            return;
        }
        int statusIndex = status.getSelectionModel().getSelectedIndex();
        int typeIndex = type.getSelectionModel().getSelectedIndex();
        var result = HistoryQuery.filter(service.local() ? service.historyTickets() : connectedTickets, search.getText(),
                statusIndex > 0 ? Status.values()[statusIndex - 1] : null,
                typeIndex > 0 ? Type.values()[typeIndex - 1] : null);
        count.setText(result.isEmpty() && !historyStatus.getText().isEmpty() ? ""
                : result.size() + (result.size() == 1 ? " matching order" : " matching orders"));
        cards.getChildren().clear();
        result.forEach(ticket -> cards.getChildren().add(card(ticket)));
        if (result.isEmpty() && historyStatus.getText().isEmpty()) {
            cards.getChildren().add(label("No orders match these filters", "empty"));
        }
    }

    public void clearWorkspace() {
        connectedTickets = List.of();
        search.clear();
        historyStatus.setText("");
        reload.setDisable(false);
        refresh();
    }

    public void loadHistory() {
        if (!(service instanceof SpringBootKitchenService rest) || reload.isDisabled()) return;
        reload.setDisable(true);
        historyStatus.setText("Reading order history from the server…");
        refresh();
        var scope = rest.signedInStaff();
        rest.loadHistory().whenComplete((tickets, error) -> Platform.runLater(() -> {
            if (scope != rest.signedInStaff()) return;
            reload.setDisable(false);
            if (error == null) {
                connectedTickets = tickets;
                historyStatus.setText("");
            } else {
                connectedTickets = List.of();
                historyStatus.setText("Order history could not be read from the server. Check the connection and staff credential.");
            }
            refresh();
        }));
    }

    public void refreshConnection() {
        KitchenSync.Status current = sync.status();
        connection.setText(current.label);
        connectionDetails.setText(switch (current) {
            case LOCAL -> "Orders and changes are held in memory for this session. The shared backend is unavailable and server synchronization is inactive.";
            case LOADING -> "Reading authoritative tickets from the shared server.";
            case FAILED -> sync.message();
            case OFFLINE -> "The shared server is unavailable. Order updates require a connection.";
            case CONNECTED -> "Active tickets synchronize automatically. Refresh tickets is also available.";
        });
    }

    private VBox card(Ticket ticket) {
        var completion = ticket.completion();
        String orderType = ticket.type() == Type.DINE_IN ? "Dine-in" : "Takeaway";
        String items = ticket.items().stream().map(item -> item.quantity() + " × " + item.name()
                        + (item.server() != null && "DECLINED".equals(item.server().allergyReviewStatus())
                            ? " (Declined — Allergy Safety)" : "")
                        + (ticket.hasPackagingPreference() ? " | "
                            + com.roseroots.kitchen.components.PackagingLabel.split(item.quantity(), item.packagedQuantity()) : ""))
                .collect(Collectors.joining(" · "));
        String reached = completion.at() == null ? text(completion.status()) + " time unavailable"
                : text(completion.status()) + " " + TIME.format(completion.at());
        String badge = switch (completion.status()) {
            case READY -> "delayed";
            case SERVED, COLLECTED -> "normal";
            case CANCELLED -> "rush";
        };
        FlowPane headline = new FlowPane(6, 4, label(ticket.displayReference(), "ticket-id"),
                label(ticket.destination(), "destination"), label(orderType, "metadata"),
                label(text(completion.status()), badge));
        VBox card = new VBox(4, headline, label(items, "item-name"),
                label("Ordered " + TIME.format(ticket.orderedAt()) + " · " + reached, "metadata"));
        if (ticket.server() != null) {
            var inspect = new Button("Order details");
            inspect.setOnAction(event -> inspectOrder.accept(ticket));
            if (ticket.server().handoff() != null) {
                card.getChildren().add(label(ticket.server().handoff().summary(), "metadata"));
            }
            card.getChildren().add(inspect);
            if (service instanceof SpringBootKitchenService remote && remote.signedInStaff() != null
                    && "SUPERVISOR".equals(remote.signedInStaff().role())) {
                var audit = new Button("Operational audit");
                audit.setOnAction(event -> com.roseroots.kitchen.components.OrderAuditDialog.showForSupervisor(
                        getScene().getWindow(), remote, ticket.server().id().toString()));
                card.getChildren().add(audit);
            }
        }
        if (service instanceof com.roseroots.kitchen.service.http.SpringBootKitchenService remote
                && remote.signedInStaff() != null && !remote.signedInStaff().role().equals("WAITER")) {
            for (var item : ticket.items()) {
                var history = new Button("Preparation history · " + item.name());
                history.setOnAction(event -> OrderDetails.showHistory(remote, item, this));
                card.getChildren().add(history);
            }
        }
        card.getStyleClass().addAll("ticket", "history-card");
        return card;
    }

    private static VBox heading(String title, Label subtitle) {
        VBox heading = new VBox(3, label(title, "lane-title"));
        heading.getStyleClass().add("lane-heading");
        if (subtitle != null) {
            heading.getChildren().add(subtitle);
        }
        return heading;
    }

    private static String text(Status value) {
        return value.name().charAt(0) + value.name().substring(1).toLowerCase(Locale.ROOT);
    }

    private static Label label(String text, String style) {
        Label label = new Label(text);
        label.setWrapText(true);
        label.getStyleClass().add(style);
        return label;
    }
}
