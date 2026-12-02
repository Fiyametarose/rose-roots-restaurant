package com.roseroots.customer.screens;

import com.roseroots.customer.components.CustomerShell;
import com.roseroots.customer.components.DishCustomizer;
import com.roseroots.customer.components.FoodCard;
import com.roseroots.customer.components.InterfaceIcon;
import com.roseroots.customer.components.MenuPhoto;
import com.roseroots.customer.models.OrderHistory;
import com.roseroots.customer.models.Ordering;
import com.roseroots.customer.models.ServiceMode;
import com.roseroots.customer.models.TerminalSession;
import com.roseroots.customer.services.OrderTrackingService;
import com.roseroots.customer.services.RestaurantSettings;
import com.roseroots.customer.state.CustomerState;
import com.roseroots.customer.utils.MenuText;
import com.roseroots.customer.utils.Messages;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.Currency;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Consumer;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.util.Duration;

public final class OrdersScreen extends javafx.scene.layout.StackPane {
    private enum Filter { ALL, CURRENT, RECENT }

    private final CustomerState customer;
    private final Runnable browseMenu;
    private final TerminalSession session;
    private final OrderTrackingService service;
    private final Messages messages;
    private final Label notice;
    private final Label heading;
    private final VBox cards = new VBox(10);
    private final VBox summary = new VBox(9);
    private final FlowPane filters = new FlowPane(8, 6);
    private final Button bill;
    private final Button backToOrders;
    private final Timeline freshness;
    private final VBox billPanel;
    private final java.util.Map<UUID, Label> estimates = new java.util.HashMap<>();
    private com.roseroots.customer.services.api.RestAcceptedItemChanges itemChanges;
    private com.roseroots.customer.services.MenuService itemMenu;
    private com.roseroots.customer.services.api.RestOrderFeedback feedback;

    public OrdersScreen withFeedback(com.roseroots.customer.services.api.RestOrderFeedback service) {
        feedback = service;
        return this;
    }

    public OrdersScreen withItemChanges(com.roseroots.customer.services.api.RestAcceptedItemChanges changes,
                                         com.roseroots.customer.services.MenuService menu) {
        itemChanges = changes;
        itemMenu = menu;
        return this;
    }

    private OrderTrackingService.Watch watch;
    private OrderHistory history;
    private Filter filter = Filter.ALL;
    private boolean showingBill;
    private OrderTrackingService.State connectionState = OrderTrackingService.State.LOADING;
    private int subscription;

    public OrdersScreen(RestaurantSettings settings, CustomerState customer, OrderTrackingService service,
                        Consumer<Locale> language, Runnable home, Runnable menu, Runnable cart,
                        Consumer<String> category, boolean fixture) {
        this.customer = customer;
        this.browseMenu = menu;
        this.session = customer.terminalSession();
        this.service = service;
        messages = new Messages(customer.locale());
        var shell = new CustomerShell(settings, customer, messages, language, home, cart);
        shell.displayCategories(customer.menu().catalog(), customer.locale(), category);
        shell.showOrdersAccess(() -> showBill(false), true);

        heading = label("orders.title", "catalog-heading");
        heading.getStyleClass().add("confirmation-heading");
        heading.setId("orders-heading");
        notice = label("orders.loading", "orders-notice");
        notice.setId("orders-connection");
        var group = new ToggleGroup();
        for (var option : Filter.values()) {
            var button = new ToggleButton(messages.text("orders.filter." + option.name().toLowerCase(Locale.ROOT)));
            button.getStyleClass().add("orders-filter");
            button.setId("orders-filter-" + option.name().toLowerCase(Locale.ROOT));
            button.setToggleGroup(group);
            button.setSelected(option == Filter.ALL);
            button.setOnAction(event -> {
                button.setSelected(true);
                filter = option;
                renderList();
            });
            filters.getChildren().add(button);
        }

        var more = CustomerShell.action(messages.text("orders.more"), true, menu);
        more.setId("order-more");
        more.setMaxWidth(Double.MAX_VALUE);
        bill = CustomerShell.action(messages.text("orders.viewBill"), false, () -> showBill(true));
        bill.setId("view-my-bill");
        bill.setMaxWidth(Double.MAX_VALUE);
        backToOrders = CustomerShell.action(messages.text("orders.back"), false, () -> showBill(false));
        backToOrders.setId("bill-back");
        backToOrders.setMaxWidth(Double.MAX_VALUE);
        var billHeading = label("orders.runningBill", "orders-bill-heading");
        billHeading.setGraphic(new InterfaceIcon(InterfaceIcon.Kind.ORDERS));
        var billHeader = new VBox(4, billHeading,
                FoodCard.label(CustomerShell.sessionContext(customer, messages), "orders-bill-context"));
        billHeader.getStyleClass().add("orders-bill-header");
        billPanel = new VBox(11, billHeader, summary, more, bill, backToOrders);
        billPanel.getStyleClass().addAll("dish-information", "orders-bill-panel");
        var listScroll = scroll(cards);
        var billScroll = scroll(billPanel);
        var columns = new HBox(13, listScroll, billScroll);
        listScroll.prefWidthProperty().bind(columns.widthProperty().subtract(13).multiply(.68));
        billScroll.prefWidthProperty().bind(columns.widthProperty().subtract(13).multiply(.32));
        HBox.setHgrow(listScroll, Priority.ALWAYS);
        HBox.setHgrow(billScroll, Priority.ALWAYS);
        var responsive = new javafx.scene.layout.StackPane(columns);
        responsive.setMinHeight(0);
        responsive.widthProperty().addListener((property, previous, width) -> {
            if (width.doubleValue() < 620 && responsive.getChildren().contains(columns)) {
                listScroll.setContent(null);
                billScroll.setContent(null);
                responsive.getChildren().setAll(scroll(new VBox(12, cards, billPanel)));
            } else if (width.doubleValue() >= 620 && !responsive.getChildren().contains(columns)) {
                var old = (ScrollPane) responsive.getChildren().getFirst();
                ((VBox) old.getContent()).getChildren().clear();
                listScroll.setContent(cards);
                billScroll.setContent(billPanel);
                responsive.getChildren().setAll(columns);
            }
        });
        VBox.setVgrow(responsive, Priority.ALWAYS);
        var titleRow = new FlowPane(16, 8, heading, filters);
        titleRow.setAlignment(Pos.CENTER_LEFT);
        var body = new VBox(9, titleRow, notice, responsive);
        if (fixture) body.getChildren().add(0, label("orders.fixture", "customization-warning"));
        body.getStyleClass().add("catalog-content");
        shell.showContent(body, false);
        getChildren().add(shell);

        freshness = new Timeline(new KeyFrame(Duration.seconds(1), event -> refreshEstimates()));
        freshness.setCycleCount(Timeline.INDEFINITE);
        sceneProperty().addListener((property, previous, current) -> {
            if (current == null) {
                subscription++;
                if (watch != null) watch.close();
                watch = null;
                freshness.stop();
            } else {
                connect();
                freshness.play();
            }
        });
        showBill(session != null && session.status() == TerminalSession.Status.CLOSED);
    }

    private void connect() {
        if (session == null || session.sessionId() == null || session.device().demo()) {
            receive(new OrderTrackingService.Update(OrderTrackingService.State.DISCONNECTED, null));
            return;
        }
        int generation = ++subscription;
        try {
            watch = service.watch(Ordering.canonicalId(session.sessionId()), update -> Platform.runLater(() -> {
                if (generation == subscription && getScene() != null && sameVisit(session, customer.terminalSession())) receive(update);
            }));
        } catch (RuntimeException error) {
            receive(new OrderTrackingService.Update(OrderTrackingService.State.ERROR, null));
        }
    }

    static boolean sameVisit(TerminalSession expected, TerminalSession current) {
        return expected != null && current != null && expected.sessionId() != null
                && expected.sessionId().equals(current.sessionId()) && expected.mode() == current.mode()
                && expected.device().deviceId().equals(current.device().deviceId());
    }

    private void receive(OrderTrackingService.Update update) {
        var snapshot = update.history();
        if (snapshot != null && (session == null || !snapshot.sessionId().toString().equals(session.sessionId())
                || snapshot.orders().stream().anyMatch(order -> order.mode() != session.mode())
                || history != null && snapshot.isOlderThan(history))) {
            connectionState = OrderTrackingService.State.ERROR;
            renderList();
            notice.setText(messages.text("orders.error"));
            refreshEstimates();
            return;
        }
        boolean availabilityChanged = connectionState != update.state();
        connectionState = update.state();
        var status = switch (connectionState) {
            case LOADING -> "orders.loading";
            case LIVE -> "orders.live";
            case DISCONNECTED -> history == null ? "orders.disconnected" : "orders.stale";
            case RECONNECTING -> "orders.reconnecting";
            case ERROR -> "orders.error";
        };
        notice.setText(messages.text(status));
        boolean dataChanged = snapshot != null && !snapshot.equals(history);
        if (dataChanged) history = snapshot;
        if (availabilityChanged || dataChanged) renderList();
        if (dataChanged) renderSummary();
        refreshEstimates();
    }

    private void refreshAfterItemChange() {
        if (watch != null) watch.close();
        connect();
    }

    private Runnable afterReceipt = () -> {};

    public OrdersScreen withPayments(com.roseroots.customer.services.PaymentService service,
                                     com.roseroots.customer.state.PaymentCheckout.Journal journal) {
        var payment = CustomerShell.action(messages.text("pay.action"), true, () -> {
            var checkout = new com.roseroots.customer.state.PaymentCheckout(service, journal,
                    Ordering.canonicalId(session.sessionId()));
            var dialog = new com.roseroots.customer.components.PaymentDialog(getScene().getWindow(), customer.locale(),
                    CustomerShell.sessionContext(customer, messages), checkout);
            var hidden = dialog.getOnHidden();
            dialog.setOnHidden(event -> {
                if (hidden != null) hidden.handle(event);
                afterReceipt.run();
            });
            dialog.show();
        });
        payment.setId("open-payments");
        payment.setMaxWidth(Double.MAX_VALUE);
        payment.visibleProperty().bind(backToOrders.visibleProperty());
        payment.managedProperty().bind(payment.visibleProperty());
        boolean available = service != null && session != null && session.sessionId() != null && !session.device().demo();
        payment.setDisable(!available);
        billPanel.getChildren().add(2, payment);
        if (!available) {
            var explanation = FoodCard.label(messages.text("pay.unavailable"), "catalog-muted");
            explanation.setWrapText(true);
            explanation.visibleProperty().bind(payment.visibleProperty());
            explanation.managedProperty().bind(explanation.visibleProperty());
            billPanel.getChildren().add(3, explanation);
        }
        return this;
    }

    public OrdersScreen withVisitFinish(com.roseroots.customer.services.api.RestPaymentClient service,
                                       java.util.function.BooleanSupplier localWork, Runnable finished) {
        if (service == null || session == null || session.sessionId() == null || session.device().demo()) return this;
        var notice = FoodCard.label("", "catalog-muted");
        notice.setWrapText(true);
        notice.visibleProperty().bind(backToOrders.visibleProperty().and(notice.textProperty().isNotEmpty()));
        notice.managedProperty().bind(notice.visibleProperty());
        var retry = CustomerShell.action(messages.text("session.retry"), false, () -> {});
        var retryAvailable = new javafx.beans.property.SimpleBooleanProperty(false);
        retry.visibleProperty().bind(backToOrders.visibleProperty().and(retryAvailable));
        retry.managedProperty().bind(retry.visibleProperty());
        var completion = new javafx.animation.PauseTransition(javafx.util.Duration.seconds(5));
        var visitId = Ordering.canonicalId(session.sessionId());
        java.util.function.BooleanSupplier current = () -> getScene() != null && customer.terminalSession() == session;
        boolean[] closing = {false};
        boolean[] invited = {false};
        Runnable finish = () -> {
            if (!current.getAsBoolean() || closing[0]) return;
            if (localWork.getAsBoolean()) {
                notice.setText(messages.text("orders.finishLocalWork"));
                return;
            }
            retryAvailable.set(false);
            closing[0] = true;
            setDisable(true);
            service.finishVisit(visitId).whenComplete((done, failure) ->
                javafx.application.Platform.runLater(() -> {
                    closing[0] = false;
                    setDisable(false);
                    if (!current.getAsBoolean()) return;
                    if (failure == null && Boolean.TRUE.equals(done)) {
                        finished.run();
                        return;
                    }
                    Throwable reason = failure;
                    while (reason instanceof java.util.concurrent.CompletionException && reason.getCause() != null) reason = reason.getCause();
                    String code = reason instanceof com.roseroots.customer.services.OrderService.Problem problem ? problem.code() : "";
                    retryAvailable.set(switch (code) {
                        case "HANDOFF_REQUIRED", "VISIT_NOT_COMPLETE", "PAYMENT_PENDING",
                                "OUTSTANDING_BALANCE", "CHEF_DECISION_PENDING" -> false;
                        default -> true;
                    });
                    if (!retryAvailable.get()) {
                        invited[0] = false;
                        completion.playFromStart();
                    }
                    notice.setText(messages.text(switch (code) {
                        case "HANDOFF_REQUIRED" -> "orders.finishHandoff";
                        case "VISIT_NOT_COMPLETE", "PAYMENT_PENDING", "OUTSTANDING_BALANCE", "CHEF_DECISION_PENDING" -> "orders.finishBlocked";
                        default -> "orders.finishRetry";
                    }));
                }));
        };
        boolean[] checking = {false};
        Runnable check = () -> {
            if (!current.getAsBoolean() || checking[0] || invited[0]) return;
            checking[0] = true;
            completion.stop();
            retryAvailable.set(false);
            service.balance(visitId).whenComplete((balance, failure) -> javafx.application.Platform.runLater(() -> {
                if (!current.getAsBoolean()) return;
                try {
                    if (failure == null && !localWork.getAsBoolean()
                            && com.roseroots.customer.services.api.RestPaymentClient.readyForReviewInvitation(balance)) {
                        var owner = getScene().getWindow();
                        if (javafx.stage.Window.getWindows().stream().anyMatch(window -> window instanceof javafx.stage.Stage stage
                                && stage.getOwner() == owner && stage.isShowing())) {
                            completion.playFromStart();
                            return;
                        }
                        customer.clearDraft(true);
                        invited[0] = true;
                        notice.setText("");
                        new com.roseroots.customer.components.VisitReviewInvitation(getScene().getWindow(), customer, current, finish).show();
                    } else {
                        notice.setText(failure != null ? messages.text("orders.finishRetry") : "");
                        retryAvailable.set(failure != null);
                        completion.playFromStart();
                    }
                } finally {
                    checking[0] = false;
                }
            }));
        };
        retry.setOnAction(event -> {
            if (invited[0]) finish.run();
            else check.run();
        });
        completion.setOnFinished(event -> check.run());
        sceneProperty().addListener((property, old, scene) -> {
            if (scene == null) completion.stop();
            else completion.playFromStart();
        });
        afterReceipt = () -> {
            if (invited[0]) finish.run();
            else check.run();
        };
        billPanel.getChildren().addAll(notice, retry);
        return this;
    }

    private void showBill(boolean value) {
        showingBill = value;
        heading.setText(messages.text(value ? "orders.billTitle" : "orders.title"));
        visibility(filters, !value);
        visibility(backToOrders, value);
        visibility(bill, !value);
        renderList();
        renderSummary();
    }

    private void renderList() {
        cards.getChildren().clear();
        estimates.clear();
        if (history == null) return;
        if (history.orders().isEmpty()) {
            cards.getChildren().add(label("orders.empty", "cart-empty"));
            return;
        }
        if (showingBill) {
            var billed = history.orders().stream().filter(order -> !OrderHistory.billedLines(order).isEmpty()).toList();
            if (billed.isEmpty()) cards.getChildren().add(label("orders.noBillable", "cart-empty"));
            billed.forEach(order -> cards.getChildren().add(billCard(order)));
            return;
        }
        if (filter != Filter.RECENT) renderSection(true);
        if (filter != Filter.CURRENT) renderSection(false);
        refreshEstimates();
    }

    private void renderSection(boolean current) {
        var orders = history.orders().stream().filter(order -> OrderHistory.current(order) == current).toList();
        if (orders.isEmpty()) {
            if (filter != Filter.ALL) cards.getChildren().add(label("orders.filterEmpty", "cart-empty"));
            return;
        }
        var title = FoodCard.label(messages.text(current ? "orders.current" : "orders.recent")
                + " (" + orders.size() + ")", "orders-section");
        cards.getChildren().add(title);
        orders.forEach(order -> cards.getChildren().add(orderCard(order)));
    }

    private VBox orderCard(Ordering.Accepted order) {
        var box = card(order);
        boolean current = OrderHistory.current(order);
        if (!current) box.getStyleClass().add("orders-card-completed");
        var steps = new FlowPane(6, 5);
        List<Ordering.Status> stages = List.of(Ordering.Status.RECEIVED, Ordering.Status.PREPARING,
                Ordering.Status.READY, order.mode() == ServiceMode.DINE_IN ? Ordering.Status.SERVED : Ordering.Status.COLLECTED);
        if (!current || !stages.contains(order.status())) {
            steps.getChildren().add(status(order.status()));
        } else {
            int index = stages.indexOf(order.status());
            for (int i = 0; i < stages.size(); i++) {
                var label = status(stages.get(i));
                label.getStyleClass().add(i == index ? "orders-stage-active" : i < index ? "orders-stage-done" : "orders-stage-next");
                steps.getChildren().add(label);
            }
        }
        box.getChildren().add(steps);
        if (order.status() == Ordering.Status.PREPARING) {
            int ready = order.lines().stream().mapToInt(Ordering.AcceptedLine::readyQuantity).sum();
            int required = order.lines().stream().filter(line -> line.preparation() != Ordering.Status.CANCELLED)
                    .mapToInt(line -> line.pricing().quantity()).sum();
            if (ready > 0 && ready < required) {
                var digits = java.text.NumberFormat.getIntegerInstance(customer.locale());
                box.getChildren().add(FoodCard.label(messages.text("orders.partiallyReady") + " · "
                        + digits.format(ready) + " / " + digits.format(required), "orders-review"));
            }
        }
        int handedOff = order.lines().stream().mapToInt(Ordering.AcceptedLine::handedOffQuantity).sum();
        int outstanding = order.lines().stream().mapToInt(Ordering.AcceptedLine::outstandingQuantity).sum();
        int ready = order.lines().stream().mapToInt(Ordering.AcceptedLine::readyQuantity).sum();
        if (handedOff > 0 && (ready > 0 || outstanding > 0)) {
            box.getChildren().add(FoodCard.label(
                    handoffProgress(handedOff, ready, outstanding, order.mode()), "orders-review"));
        }
        if (order.status() == Ordering.Status.RECEIVED || order.status() == Ordering.Status.PREPARING) {
            var eta = new Label();
            eta.getStyleClass().add("orders-estimate");
            visibility(eta, false);
            estimates.put(order.id(), eta);
            box.getChildren().add(eta);
        }
        var items = new VBox(6);
        var orderActions = new FlowPane(8, 6);
        order.lines().forEach(line -> items.getChildren().add(item(order, line, orderActions)));
        var catalog = customer.menu().catalog();
        var first = catalog == null ? null : order.lines().stream()
                .filter(line -> line.preparation() != Ordering.Status.CANCELLED && line.review() != Ordering.Review.DECLINED)
                .map(line -> catalog.item(line.pricing().menuItemId().toString()))
                .filter(dish -> dish != null && dish.image() != null && !dish.image().isBlank())
                .findFirst().orElse(null);
        if (first == null) {
            box.getChildren().add(items);
        } else {
            var photo = new MenuPhoto(first.image(), messages.text("catalog.noPhoto"), current ? 105 : 64);
            photo.setMinWidth(100);
            photo.setPrefWidth(122);
            photo.setMaxWidth(130);
            var row = new HBox(10, photo, items);
            HBox.setHgrow(items, Priority.ALWAYS);
            box.getChildren().add(row);
        }
        if (session != null && session.allowsCart()) {
            var assistance = CustomerShell.action(messages.text("assistance.type.order_enquiry"), false, () ->
                    new com.roseroots.customer.components.AssistanceDialog(getScene().getWindow(), customer, false, order).show());
            assistance.setId("assistance-for-order");
            orderActions.getChildren().add(assistance);
        }
        if (!orderActions.getChildren().isEmpty() && orderActions.getParent() == null) box.getChildren().add(orderActions);
        return box;
    }

    private VBox item(Ordering.Accepted order, Ordering.AcceptedLine line, FlowPane orderActions) {
        var price = line.pricing();
        if (line.review() == Ordering.Review.DECLINED) return declinedItem(order, line);
        String detail = statusText(line.preparation());
        if (line.billable()) detail += "  ·  " + money(price.extendedMinor());
        var item = new VBox(3, row(price.name() + "  ×" + price.quantity(), detail, "dish-description"));
        item.getStyleClass().add("orders-item");
        if (order.mode() == ServiceMode.DINE_IN && order.lines().stream().anyMatch(other -> other.pricing().packagedQuantity() > 0)
                && line.preparation() != Ordering.Status.CANCELLED) {
            item.getChildren().add(FoodCard.label(MenuText.packaging(messages, customer.locale(),
                    price.quantity(), price.packagedQuantity()), "dish-description"));
        }
        if (line.handedOffQuantity() > 0
                && (line.readyQuantity() > 0 || line.outstandingQuantity() > 0)) {
            item.getChildren().add(FoodCard.label(handoffProgress(line.handedOffQuantity(), line.readyQuantity(),
                    line.outstandingQuantity(), order.mode()), "orders-review"));
        }
        price.options().forEach(option -> item.getChildren().add(FoodCard.label(option.name(), "catalog-muted")));
        if (line.preparation() != Ordering.Status.CANCELLED && line.review() != Ordering.Review.NOT_REQUIRED) {
            String key = "orders.review." + line.review().name().toLowerCase(Locale.ROOT);
            var reviewStyle = switch (line.review()) {
                case APPROVED_FOR_PREPARATION -> "orders-review-approved";
                default -> "orders-review";
            };
            item.getChildren().add(label(key, reviewStyle));
        }
        if (line.allergy().disclosed()) {
            String disclosure = java.util.stream.Stream.concat(line.allergy().allergens().stream().sorted()
                    .map(allergen -> DishCustomizer.allergenLabel(messages, allergen)),
                    java.util.stream.Stream.of(line.allergy().other()).filter(value -> !value.isBlank()))
                    .collect(java.util.stream.Collectors.joining(", "));
            item.getChildren().add(FoodCard.label(messages.text("custom.itemAllergies") + ": " + disclosure, "catalog-muted"));
        }
        boolean editableStage = OrderHistory.current(order) && line.preparation() == Ordering.Status.RECEIVED;
        if (editableStage && itemChanges != null && connectionState == OrderTrackingService.State.LIVE && line.changeAllowed()) {
            var edit = new javafx.scene.control.Button(messages.text("orders.itemEdit"));
            var cancel = new javafx.scene.control.Button(messages.text("orders.itemCancel"));
            edit.setId("edit-item-" + line.id());
            cancel.setId("cancel-item-" + line.id());
            edit.setOnAction(event -> new com.roseroots.customer.components.AcceptedItemDialog(
                    getScene().getWindow(), customer.locale(), itemChanges, itemMenu, order, line,
                    false, this::refreshAfterItemChange).show());
            cancel.setOnAction(event -> new com.roseroots.customer.components.AcceptedItemDialog(
                    getScene().getWindow(), customer.locale(), itemChanges, itemMenu, order, line,
                    true, this::refreshAfterItemChange).show());
            item.getChildren().add(new javafx.scene.layout.FlowPane(6, 6, edit, cancel));
        } else if (OrderHistory.current(order) && line.preparation() != Ordering.Status.SERVED
                && line.preparation() != Ordering.Status.COLLECTED && line.preparation() != Ordering.Status.CANCELLED
                && itemChanges != null) {
            String reason = connectionState == OrderTrackingService.State.LIVE ? switch (line.changeBlockedReason()) {
                case "PREPARATION_STARTED" -> "orders.change.preparing";
                case "ITEM_CANCELLED" -> "orders.change.cancelled";
                case "PAYMENT_PENDING" -> "orders.change.pending";
                case "ALREADY_SETTLED" -> "orders.change.settled";
                case "VISIT_EXPIRED" -> "orders.change.expired";
                case "VISIT_CLOSED" -> "orders.change.closed";
                default -> "orders.change.unavailable";
            } : "orders.change.network";
            var explanation = label(reason, "catalog-muted");
            explanation.setWrapText(true);
            explanation.setId("item-change-reason-" + line.id());
            item.getChildren().add(explanation);
        }
        if (feedback != null && (line.preparation() == Ordering.Status.SERVED
                || line.preparation() == Ordering.Status.COLLECTED)) {
            var rating = dishFeedbackAction(order, line);
            if (rating != null && orderActions.getParent() == null) {
                orderActions.getChildren().add(rating);
                item.getChildren().add(orderActions);
            } else if (rating != null) {
                item.getChildren().add(rating);
            }
        }
        return item;
    }

    private String handoffProgress(int handedOff, int ready, int outstanding, ServiceMode mode) {
        String key = mode == ServiceMode.DINE_IN
                ? "orders.handedOffProgress.dineIn" : "orders.handedOffProgress.takeaway";
        return new java.text.MessageFormat(messages.text(key), customer.locale())
                .format(new Object[]{handedOff, ready, outstanding});
    }

    private VBox declinedItem(Ordering.Accepted order, Ordering.AcceptedLine line) {
        var price = line.pricing();
        var title = FoodCard.label(number(order) + " · " + messages.text("orders.review.declined"),
                "orders-review-declined");
        var item = new VBox(6, title, FoodCard.label(price.name() + " ×" + price.quantity(), "dish-description"),
                label("orders.decline.reason", "dish-description"));
        item.getStyleClass().add("orders-item");
        if (!line.billable()) item.getChildren().add(label("orders.decline.billing", "dish-description"));
        price.options().forEach(option -> item.getChildren().add(FoodCard.label(option.name(), "catalog-muted")));
        if (session != null && session.isOpen() && order.sessionId().toString().equals(session.sessionId())) {
            item.getChildren().add(CustomerShell.action(messages.text("orders.decline.alternatives"), false, browseMenu));
        }
        return item;
    }

    private javafx.scene.Node dishFeedbackAction(Ordering.Accepted order, Ordering.AcceptedLine line) {
        var eligibility = line.feedback();
        String action = messages.text("feedback.dish");
        if (eligibility.rating() != null) {
            var number = java.text.NumberFormat.getIntegerInstance(customer.locale());
            return FoodCard.label(action + "  ★ " + number.format(eligibility.rating()) + " / " + number.format(5),
                    "catalog-muted");
        }
        if (!eligibility.eligible() || connectionState != OrderTrackingService.State.LIVE) {
            return null;
        }
        var button = CustomerShell.action(action, false, () -> {
            var catalog = customer.menu().catalog();
            var current = catalog != null ? catalog.item(line.pricing().menuItemId().toString()) : null;
            new com.roseroots.customer.components.OrderFeedbackDialog(getScene().getWindow(), customer.locale(),
                    feedback, order, line, number(order), current == null ? "" : current.image(),
                    this::refreshAfterItemChange).show();
        });
        button.setId("rate-dish-" + line.id());
        button.getStyleClass().add("dish-feedback-action");
        return button;
    }

    private VBox billCard(Ordering.Accepted order) {
        var box = card(order);
        for (var line : OrderHistory.billedLines(order)) {
            var price = line.pricing();
            box.getChildren().add(row(price.name() + "  ×" + price.quantity(), money(price.extendedMinor()), "dish-description"));
            box.getChildren().add(row(messages.text("cart.baseUnit"), money(price.baseUnitMinor()), "catalog-muted"));
            price.options().forEach(option -> box.getChildren().add(row(option.name(),
                    money(option.unitAdjustmentMinor()), "catalog-muted")));
        }
        var totals = order.totals();
        if (totals.serviceMinor() > 0) box.getChildren().add(row(messages.text("confirm.serviceCharge"), money(totals.serviceMinor()), "catalog-muted"));
        if (totals.taxMinor() > 0) box.getChildren().add(row(messages.text("confirm.tax"), money(totals.taxMinor()), "catalog-muted"));
        box.getChildren().add(row(messages.text("orders.orderTotal"), money(totals.totalMinor()), "dish-section-heading"));
        return box;
    }

    private VBox card(Ordering.Accepted order) {
        var number = FoodCard.label(number(order), "orders-card-heading");
        number.setTooltip(new Tooltip(order.id().toString()));
        number.setAccessibleText(messages.text("orders.number") + " " + order.id());
        var time = FoodCard.label(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withLocale(customer.locale())
                .withZone(ZoneId.systemDefault()).format(order.acceptedAt()), "catalog-muted");
        var box = new VBox(7, new FlowPane(10, 3, number, time));
        box.getStyleClass().addAll("dish-information", "orders-card");
        return box;
    }

    private void renderSummary() {
        summary.getChildren().clear();
        bill.setDisable(history == null || history.orders().isEmpty());
        if (history == null) {
            summary.getChildren().add(label("orders.billUnavailable", "catalog-muted"));
            return;
        }
        if (!showingBill) {
            history.orders().stream().filter(order -> !OrderHistory.billedLines(order).isEmpty())
                    .forEach(order -> summary.getChildren().add(row(number(order),
                            money(history.orderTotals().getOrDefault(order.id(), order.totals()).totalMinor()), "dish-description")));
        }
        var totals = history.totals();
        summary.getChildren().add(row(messages.text("cart.subtotal"), money(totals.subtotalMinor()), "dish-description"));
        if (totals.serviceMinor() != 0) summary.getChildren().add(row(messages.text("confirm.serviceCharge"), money(totals.serviceMinor()), "dish-description"));
        if (totals.taxMinor() != 0) summary.getChildren().add(row(messages.text("confirm.tax"), money(totals.taxMinor()), "dish-description"));
        var total = row(messages.text("orders.total"), money(totals.totalMinor()), "cart-line-heading");
        total.getStyleClass().add("cart-final-total");
        total.setId("combined-bill-total");
        summary.getChildren().add(total);
    }

    private void refreshEstimates() {
        if (history == null) return;
        var now = Instant.now();
        estimates.forEach((id, label) -> {
            var estimate = connectionState == OrderTrackingService.State.LIVE
                    ? history.remaining(id, now) : java.util.Optional.<com.roseroots.customer.models.WaitEstimate>empty();
            visibility(label, estimate.isPresent());
            estimate.ifPresent(value -> label.setText(messages.text("orders.estimate") + " "
                    + MenuText.waitRange(value, customer.locale(), messages)));
        });
    }

    private Label status(Ordering.Status status) {
        return FoodCard.label(statusText(status), "orders-stage");
    }

    private String statusText(Ordering.Status status) {
        return messages.text("orders.status." + status.name().toLowerCase(Locale.ROOT));
    }

    private String number(Ordering.Accepted order) {
        return messages.text("orders.number") + " " + order.displayReference();
    }

    private String money(long minor) {
        return MenuText.price(BigDecimal.valueOf(minor, 2), Currency.getInstance("KES"), customer.locale());
    }

    private Label label(String key, String style) {
        return FoodCard.label(messages.text(key), style);
    }

    private static HBox row(String key, String value, String style) {
        var start = FoodCard.label(key, style);
        start.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(start, Priority.ALWAYS);
        var end = FoodCard.label(value, style);
        end.setMinWidth(Region.USE_PREF_SIZE);
        return new HBox(9, start, end);
    }

    private static ScrollPane scroll(Region content) {
        var pane = new ScrollPane(content);
        pane.setFitToWidth(true);
        pane.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        pane.setMinSize(0, 0);
        pane.getStyleClass().add("catalog-scroll");
        return pane;
    }

    private static void visibility(javafx.scene.Node node, boolean visible) {
        node.setVisible(visible);
        node.setManaged(visible);
    }
}
