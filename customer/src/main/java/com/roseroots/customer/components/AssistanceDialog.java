package com.roseroots.customer.components;

import com.roseroots.customer.services.AssistanceService.Context;
import com.roseroots.customer.services.AssistanceService.Type;
import com.roseroots.customer.services.AssistanceService.Status;
import com.roseroots.customer.models.Ordering;
import com.roseroots.customer.state.AssistanceState;
import com.roseroots.customer.state.CustomerState;
import com.roseroots.customer.utils.Messages;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.Locale;
import java.util.Objects;
import javafx.geometry.Pos;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextArea;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.TilePane;
import javafx.scene.layout.VBox;
import javafx.stage.Window;

public final class AssistanceDialog extends Dialog<Void> {
    private final Messages messages;
    private final AssistanceState.Visit visit;
    private final TextArea message = new TextArea();
    private final VBox requestList = new VBox(8);
    private final VBox form = new VBox(10);
    private final VBox body;
    private final ScrollPane scroll;
    private final double maxViewport;
    private boolean showExisting;
    private final VBox statusPane;
    private final javafx.scene.control.Button viewStatus;
    private final Label connection;
    private final Label result;
    private final javafx.scene.control.Button send;
    private final javafx.scene.control.Button retry;
    private final ToggleGroup types = new ToggleGroup();
    private final DateTimeFormatter time;
    private final javafx.scene.control.ComboBox<OrderChoice> orders = new javafx.scene.control.ComboBox<>();
    private final Label orderHint;
    private final java.util.UUID preselected;
    private java.util.List<com.roseroots.customer.services.AssistanceService.Request> displayedRequests;
    private boolean loadingOrders;
    private long nextOrdersRead;

    private record OrderChoice(java.util.UUID id, String display) {
        @Override public String toString() { return display; }
    }

    public AssistanceDialog(Window owner, CustomerState state, boolean fixture) {
        this(owner, state, fixture, null);
    }

    public AssistanceDialog(Window owner, CustomerState state, boolean fixture, Ordering.Accepted order) {
        initOwner(owner);
        messages = new Messages(state.locale());
        time = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withLocale(state.locale())
                .withZone(ZoneId.systemDefault());
        visit = state.assistance().visit(Context.from(state.terminalSession()));
        preselected = order == null ? null : order.id();
        orderHint = FoodCard.label(messages.text("assistance.orderRequired"), "catalog-muted");
        orders.setPromptText(messages.text("assistance.selectOrder"));
        orders.setAccessibleText(messages.text("assistance.selectOrder"));
        orders.setId("assistance-order");
        orders.setMaxWidth(Double.MAX_VALUE);
        if (order != null) {
            orders.getItems().add(choice(order));
            orders.getSelectionModel().selectFirst();
        }
        setTitle(messages.text("catalog.assistance"));
        var pane = getDialogPane();
        pane.getStylesheets().add(Objects.requireNonNull(getClass().getResource("/styles/theme.css")).toExternalForm());
        pane.getStyleClass().add("assistance-dialog");
        messages.applyDirection(pane);
        if ("am".equals(messages.language())) pane.getStyleClass().add("ethiopic");
        pane.setPrefWidth(Math.min(760, owner.getWidth() - 18));
        pane.getButtonTypes().add(ButtonType.CLOSE);
        pane.lookupButton(ButtonType.CLOSE).setId("assistance-close");
        var close = (javafx.scene.control.Button) pane.lookupButton(ButtonType.CLOSE);
        close.setText(messages.text("assistance.close"));
        close.getStyleClass().addAll("catalog-action", "action-secondary");

        var title = FoodCard.label(messages.text("assistance.title"), "dish-panel-title");
        var context = FoodCard.label(CustomerShell.sessionContext(state, messages), "catalog-muted");
        connection = FoodCard.label("", "catalog-muted");
        connection.setId("assistance-connection");
        result = FoodCard.label("", "assistance-result");
        result.setId("assistance-result");

        var grid = new TilePane(9, 8);
        grid.setPrefColumns(3);
        grid.setTileAlignment(Pos.CENTER);
        grid.setAlignment(Pos.CENTER);
        boolean takeaway = state.terminalSession() != null
                && state.terminalSession().mode() == com.roseroots.customer.models.ServiceMode.TAKEAWAY;
        for (var type : Type.values()) {
            if (takeaway && (type == Type.WAITER || type == Type.DRINKING_WATER || type == Type.BILL)) continue;
            var choice = new ToggleButton(typeLabel(type));
            choice.setId("assistance-" + type.name().toLowerCase(Locale.ROOT));
            choice.setToggleGroup(types);
            choice.setUserData(type);
            choice.setWrapText(true);
            choice.setMaxSize(Double.MAX_VALUE, Double.MAX_VALUE);
            choice.setGraphic(new InterfaceIcon(switch (type) {
                case WAITER -> InterfaceIcon.Kind.MAIN;
                case DRINKING_WATER -> InterfaceIcon.Kind.DRINK;
                case CUTLERY -> InterfaceIcon.Kind.CUTLERY;
                case NAPKINS -> InterfaceIcon.Kind.NAPKINS;
                case ORDER_HELP, ORDER_ENQUIRY -> InterfaceIcon.Kind.HELP;
                case ORDER_DELAY -> InterfaceIcon.Kind.ORDERS;
                case BILL -> InterfaceIcon.Kind.ORDERS;
                case OTHER -> InterfaceIcon.Kind.EDIT;
            }));
            choice.getStyleClass().add("assistance-choice");
            grid.getChildren().add(choice);
            if (preselected != null && type == Type.ORDER_ENQUIRY) choice.setSelected(true);
        }
        message.setPromptText(messages.text("assistance.message"));
        message.setAccessibleText(messages.text("assistance.message"));
        message.setId("assistance-message");
        message.setWrapText(true);
        message.setPrefRowCount(2);
        send = CustomerShell.action(messages.text("assistance.send"), true,
                () -> visit.send(selected(), acceptsMessage(selected()) ? message.getText() : "", selectedOrder()));
        send.setId("assistance-send");
        retry = CustomerShell.action(messages.text("assistance.retry"), true, visit::retry);
        retry.setId("assistance-retry");

        statusPane = new VBox(8, FoodCard.label(messages.text("assistance.statusTitle"), "dish-section-heading"), requestList);
        statusPane.setId("assistance-status-view");
        viewStatus = CustomerShell.action(messages.text("assistance.viewStatus"), false, () -> viewStatus(true));
        viewStatus.setId("assistance-view-status");
        var back = CustomerShell.action(messages.text("assistance.new"), false, () -> viewStatus(false));
        back.setId("assistance-new");
        statusPane.getChildren().add(back);
        var actions = new FlowPane(8, 6, send, retry, viewStatus);
        actions.setAlignment(Pos.CENTER);
        form.getChildren().addAll(grid, orders, orderHint, message, actions);
        body = new VBox(9, title, context, connection, result, form, statusPane);
        body.getStyleClass().add("assistance-body");
        body.setAlignment(Pos.TOP_CENTER);
        if (fixture) body.getChildren().addFirst(FoodCard.label(messages.text("assistance.fixture"), "customization-warning"));
        scroll = new ScrollPane(body);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        maxViewport = Math.min(525, Math.max(230, owner.getHeight() - 120));
        scroll.setPrefViewportHeight(Math.min(maxViewport, 415));
        scroll.getStyleClass().add("catalog-scroll");
        pane.setContent(scroll);
        types.selectedToggleProperty().addListener((property, old, value) -> render());
        message.textProperty().addListener((property, old, value) -> render());
        orders.valueProperty().addListener((property, old, value) -> render());
        setOnShown(event -> {
            showExisting = preselected == null;
            observation = visit.observe(this::render);
            grid.getChildren().getFirst().requestFocus();
        });
        setOnHidden(event -> {
            if (observation != null) observation.close();
            observation = null;
        });
        render();
        viewStatus(false);
    }

    private com.roseroots.customer.services.AssistanceService.Watch observation;

    private void viewStatus(boolean show) {
        visible(form, !show);
        visible(viewStatus, !show);
        visible(statusPane, show);
        fitPanel();
    }

    private void render() {
        var type = selected();
        boolean related = type != null && type.orderRelated();
        visible(orders, related);
        visible(orderHint, related && orders.getValue() == null);
        visible(message, acceptsMessage(type));
        if (related && isShowing() && visit.connection() == com.roseroots.customer.services.AssistanceService.Connection.LIVE) refreshOrders();
        send.setDisable(!visit.canSend(type, selectedOrder()) || (acceptsMessage(type) && message.getText().strip().length() > 240));
        var outcome = visit.outcome();
        visible(retry, outcome == AssistanceState.Outcome.UNCERTAIN);
        retry.setDisable(!visit.canRetry());
        connection.setText(messages.text(key("connection", visit.connection())));
        if (showExisting && visit.connection() == com.roseroots.customer.services.AssistanceService.Connection.LIVE) {
            showExisting = false;
            if (!visit.requests().isEmpty()) viewStatus(true);
        }
        String feedback = acceptsMessage(type) && message.getText().strip().length() > 240 ? "assistance.tooLong"
                : outcome != AssistanceState.Outcome.IDLE ? key("outcome", outcome)
                : type != null && visit.duplicate(type, selectedOrder()) ? "assistance.duplicate" : "";
        result.setText(feedback.isEmpty() ? "" : messages.text(feedback));
        visible(result, !feedback.isEmpty());
        var requests = visit.requests();
        if (!requests.equals(displayedRequests)) updateHistory(requests);
        fitPanel();
    }

    private void updateHistory(java.util.List<com.roseroots.customer.services.AssistanceService.Request> requests) {
        double scrollPosition = scroll.getVvalue();
        displayedRequests = requests;
        requestList.getChildren().clear();
        for (var item : requests) {
            var card = new VBox(4, FoodCard.label(typeLabel(item.type()), "dish-section-heading"),
                    FoodCard.label(messages.text(item.type().orderRelated() && item.status() == com.roseroots.customer.services.AssistanceService.Status.COMPLETED
                            ? "assistance.status.resolved" : item.orderId() != null && item.status() == Status.SUBMITTED
                            ? "assistance.status.received" : key("status", item.status())), "assistance-result"),
                    FoodCard.label(time.format(item.submittedAt()), "catalog-muted"));
            if (item.orderId() != null) card.getChildren().add(FoodCard.label(messages.text("orders.number") + " "
                    + isolateOrderNumbers(item.orderNumber()) + " · " + messages.text("orders.status." + item.orderStatus().name().toLowerCase(Locale.ROOT)), "catalog-muted"));
            if (!item.message().isBlank()) card.getChildren().add(messageLabel(item.message()));
            item.events().forEach(entry -> {
                var heading = messages.text("assistance.event." + entry.action().toLowerCase(Locale.ROOT)) + " · " + time.format(entry.at());
                card.getChildren().add(FoodCard.label(heading, "catalog-muted"));
                if (!entry.message().isBlank()) card.getChildren().add(messageLabel(entry.message()));
            });
            card.getStyleClass().add("dish-information");
            requestList.getChildren().add(card);
        }
        if (requestList.getChildren().isEmpty()) {
            requestList.getChildren().add(FoodCard.label(messages.text("assistance.empty"), "catalog-muted"));
        }
        scroll.setVvalue(scrollPosition);
    }

    private Label messageLabel(String body) {
        var orientation = messageOrientation(body);
        var label = FoodCard.label(orientation == javafx.geometry.NodeOrientation.RIGHT_TO_LEFT
                ? isolateOrderNumbers(body) : body, "dish-description");
        label.setNodeOrientation(orientation);
        return label;
    }

    private static final java.util.regex.Pattern ORDER_NUMBER = java.util.regex.Pattern.compile("#[0-9]+");

    static String isolateOrderNumbers(String displayText) {
        return ORDER_NUMBER.matcher(displayText).replaceAll("\u200E$0\u200E");
    }

    static javafx.geometry.NodeOrientation messageOrientation(String body) {
        return new java.text.Bidi(body, java.text.Bidi.DIRECTION_DEFAULT_LEFT_TO_RIGHT).baseIsLeftToRight()
                ? javafx.geometry.NodeOrientation.LEFT_TO_RIGHT : javafx.geometry.NodeOrientation.RIGHT_TO_LEFT;
    }

    private void refreshOrders() {
        if (loadingOrders || orders.isShowing() || System.nanoTime() < nextOrdersRead) return;
        loadingOrders = true;
        visit.orders().whenComplete((choices, failure) -> javafx.application.Platform.runLater(() -> {
            loadingOrders = false;
            nextOrdersRead = System.nanoTime() + java.time.Duration.ofSeconds(10).toNanos();
            if (!isShowing() || failure != null) return;
            var selected = orders.getValue() == null ? preselected : orders.getValue().id();
            var available = choices.stream().map(this::choice).toList();
            if (!available.equals(orders.getItems())) orders.getItems().setAll(available);
            orders.setValue(available.stream().filter(entry -> entry.id().equals(selected)).findFirst()
                    .orElse(available.size() == 1 ? available.getFirst() : null));
            render();
        }));
    }

    private OrderChoice choice(Ordering.Accepted order) {
        return new OrderChoice(order.id(), messages.text("orders.number") + " " + isolateOrderNumbers(order.displayReference())
                + " · " + messages.text("orders.status." + order.status().name().toLowerCase(Locale.ROOT)));
    }

    private java.util.UUID selectedOrder() {
        return selected() != null && selected().orderRelated() && orders.getValue() != null ? orders.getValue().id() : null;
    }

    private static boolean acceptsMessage(Type type) {
        return type == Type.OTHER || type != null && type.orderRelated();
    }

    private boolean sizing;

    private void fitPanel() {
        if (!isShowing() || sizing) return;
        sizing = true;
        javafx.application.Platform.runLater(() -> {
            sizing = false;
            if (!isShowing()) return;
            double width = scroll.getViewportBounds().getWidth();
            if (width > 0) {
                double height = Math.min(maxViewport, Math.ceil(body.prefHeight(width)));
                if (Math.abs(height - scroll.getPrefViewportHeight()) > 2) {
                    scroll.setPrefViewportHeight(height);
                    getDialogPane().getScene().getWindow().sizeToScene();
                }
            }
        });
    }

    private Type selected() {
        return types.getSelectedToggle() == null ? null : (Type) types.getSelectedToggle().getUserData();
    }

    private String typeLabel(Type type) { return messages.text(key("type", type)); }

    private static String key(String group, Enum<?> value) {
        return "assistance." + group + "." + value.name().toLowerCase(Locale.ROOT);
    }

    private static void visible(javafx.scene.Node node, boolean show) {
        node.setVisible(show);
        node.setManaged(show);
    }
}
