package com.roseroots.customer.components;

import com.roseroots.customer.models.Payment;
import com.roseroots.customer.services.OrderService.Problem;
import com.roseroots.customer.state.PaymentCheckout;
import com.roseroots.customer.utils.MenuText;
import com.roseroots.customer.utils.Messages;
import java.math.BigDecimal;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.Currency;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.RadioButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.BorderPane;
import javafx.scene.control.TextField;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.VBox;
import javafx.stage.Window;
import javafx.util.Duration;

public final class PaymentDialog extends Dialog<Void> {
    private final Locale locale;
    private final Messages messages;
    private final PaymentCheckout checkout;
    private final Label balance;
    private final Label notice;
    private final Label status;
    private final VBox receipt = new VBox(8);
    private final RadioButton cash;
    private final RadioButton mpesa;
    private final ToggleGroup methods = new ToggleGroup();
    private final TextField phone = new TextField();
    private final VBox mpesaAmounts;
    private final VBox methodPanel;
    private final VBox phonePanel;
    private final Label recovery;
    private final Button start;
    private final Button retry;
    private final Button cancel;
    private final Timeline poll;
    private PaymentCheckout.View current;
    private boolean busy;
    private boolean needsRefresh;
    private int generation;

    public PaymentDialog(Window owner, Locale locale, String context, PaymentCheckout checkout) {
        this.locale = locale;
        this.checkout = checkout;
        messages = new Messages(locale);
        initOwner(owner);
        setTitle(messages.text("pay.title"));
        var pane = getDialogPane();
        pane.getStyleClass().addAll("assistance-dialog", "payment-dialog");
        if ("am".equals(messages.language())) pane.getStyleClass().add("ethiopic");
        messages.applyDirection(pane);
        var css = getClass().getResource("/styles/theme.css");
        pane.getStylesheets().add(css.toExternalForm());
        if (owner.getScene().getRoot().getStyle() != null) pane.setStyle(owner.getScene().getRoot().getStyle());
        var close = new ButtonType(messages.text("pay.close"), ButtonBar.ButtonData.CANCEL_CLOSE);
        pane.getButtonTypes().add(close);
        pane.lookupButton(close).getStyleClass().addAll("catalog-action", "action-secondary");
        pane.setPrefWidth(Math.min(640, Math.max(300, owner.getWidth() - 56)));

        var title = label("pay.title", "dish-panel-title");
        balance = label("pay.loading", "payment-bill");
        balance.setId("payment-balance");
        status = paymentMessage("payment-status");
        status.setId("payment-status");
        notice = paymentMessage("payment-guidance");
        recovery = paymentMessage("payment-guidance");
        cash = methodButton(Payment.Method.CASH, "payment-cash");
        mpesa = methodButton(Payment.Method.MPESA, "payment-mpesa");
        phone.setPromptText(messages.text("pay.phone"));
        phone.setAccessibleText(messages.text("pay.phone"));
        phone.setId("payment-phone");
        mpesaAmounts = new VBox(5);
        mpesaAmounts.getStyleClass().add("payment-amounts");
        receipt.visibleProperty().bind(javafx.beans.binding.Bindings.isNotEmpty(receipt.getChildren()));
        receipt.managedProperty().bind(receipt.visibleProperty());
        methodPanel = methodPanel(messages, cash, mpesa);
        phonePanel = phonePanel(messages, phone);
        start = CustomerShell.action(messages.text("pay.start"), true, () -> {
            var selected = selectedMethod();
            var number = selected == Payment.Method.MPESA ? Payment.kenyanPhone(phone.getText()) : null;
            perform(() -> checkout.start(current.balance(), selected, number), false);
        });
        start.setId("payment-start");
        retry = CustomerShell.action(messages.text("pay.refresh"), false, () -> perform(() -> checkout.recover(true), false));
        retry.setId("payment-refresh");
        cancel = CustomerShell.action(messages.text("pay.cancel"), false, () -> perform(() -> checkout.cancel(current.attempt()), false));
        cancel.setId("payment-cancel");
        var actions = new FlowPane(8, 8, start, cancel, retry);
        var body = new VBox(12, title, FoodCard.label(context, "catalog-muted"), balance,
                methodPanel, mpesaAmounts, phonePanel, status, recovery, notice, receipt);
        pane.setContent(paymentLayout(body, actions, owner));

        poll = new Timeline(new KeyFrame(Duration.seconds(4), event -> perform(checkout::refresh, true)));
        poll.setCycleCount(Timeline.INDEFINITE);
        setOnShown(event -> {
            perform(checkout::refresh, false);
            poll.playFromStart();
        });
        setOnHidden(event -> {
            generation++;
            poll.stop();
            busy = false;
        });
        methods.selectedToggleProperty().addListener(ignored -> updateActions());
        phone.textProperty().addListener(ignored -> updateActions());
        updateActions();
    }

    private RadioButton methodButton(Payment.Method method, String id) {
        var button = new RadioButton(messages.text(method.labelKey()));
        button.setId(id);
        button.setToggleGroup(methods);
        button.setUserData(method);
        button.setMinHeight(40);
        return button;
    }

    private Payment.Method selectedMethod() {
        var selected = methods.getSelectedToggle();
        return selected == null ? null : (Payment.Method) selected.getUserData();
    }

    private void perform(Supplier<CompletionStage<PaymentCheckout.View>> request, boolean background) {
        if (busy) return;
        busy = true;
        int active = generation;
        if (!background) {
            notice.setText(messages.text("pay.loading"));
            updateActions();
        }
        CompletableFuture.completedFuture(request).thenComposeAsync(Supplier::get)
                .whenComplete((view, failure) -> Platform.runLater(() -> {
                    if (!isShowing() || active != generation) return;
                    busy = false;
                    if (failure == null) render(view);
                    else {
                        needsRefresh = true;
                        methods.selectToggle(null);
                        var error = PaymentCheckout.root(failure);
                        var code = error instanceof Problem problem ? problem.code() : "";
                        notice.setText(messages.text(switch (code) {
                            case "BILL_VERSION_CONFLICT" -> "pay.changed";
                            case "PAYMENT_OUTCOME_UNKNOWN", "CONNECTION_INTERRUPTED" -> "pay.uncertain";
                            case "IDEMPOTENCY_CONFLICT" -> "pay.conflict";
                            default -> "pay.unavailable";
                        }));
                    }
                    updateActions();
                }));
    }

    private void render(PaymentCheckout.View view) {
        var prior = current;
        current = view;
        needsRefresh = false;
        var value = view.balance();
        var attempt = view.attempt();
        if (prior == null || prior.balance().billVersion() != value.billVersion() || !value.canStart()
                || !java.util.Objects.equals(prior.attempt(), attempt)) {
            methods.selectToggle(null);
        }
        balance.setText(messages.text("pay.payable") + " " + money(value.payable()) + "\n"
                + messages.text("pay.outstanding") + " " + money(value.outstanding()));
        if (attempt != null && !java.util.Objects.equals(prior == null ? null : prior.attempt(), attempt)) phone.clear();
        status.setText(attempt == null ? "" : messages.text(attempt.method().labelKey()) + " · "
                + messages.text(switch (attempt.status()) {
            case PENDING -> attempt.cashCollected() ? "pay.collected"
                    : attempt.cancellationRequested() ? attempt.method() == Payment.Method.MPESA
                        ? "pay.mpesaCancelRequested" : "pay.cancelRequested"
                    : attempt.method() == Payment.Method.MPESA ? "pay.mpesaPending" : "pay.pending";
            case SUCCEEDED -> "pay.succeeded";
            case FAILED -> attempt.method() == Payment.Method.MPESA ? "pay.mpesaFailed" : "pay.failed";
            case CANCELLED -> attempt.method() == Payment.Method.MPESA ? "orders.status.cancelled" : "pay.cancelled";
        }));
        if (view.receiptUnavailable()) notice.setText(messages.text("pay.receiptUnavailable"));
        else if (value.blocked().contains("HANDOFF_REQUIRED") && attempt == null) notice.setText(messages.text("orders.finishHandoff"));
        else if (value.blocked().contains("CHEF_DECISION_PENDING")) notice.setText(messages.text("pay.chefHold"));
        else if (value.blocked().contains("SESSION_NOT_OPEN") && attempt == null) notice.setText(messages.text("pay.closed"));
        else if (value.blocked().contains("ALREADY_SETTLED") && attempt == null) notice.setText(messages.text("pay.noReceiptReference"));
        else if (value.blocked().contains("NOTHING_DUE")) notice.setText(messages.text("pay.nothingDue"));
        else if (!value.cashAvailable() && attempt == null) notice.setText(messages.text("pay.unavailable"));
        else notice.setText("");
        if (prior == null || !java.util.Objects.equals(prior.receipt(), view.receipt())) renderReceipt(view.receipt());
        if (com.roseroots.customer.services.api.RestPaymentClient.readyForReviewInvitation(value)) close();
    }

    private void renderReceipt(Payment.Receipt value) {
        renderReceipt(receipt, value, messages, locale);
    }

    static void renderReceipt(VBox receipt, Payment.Receipt value, Messages messages, Locale locale) {
        receipt.getChildren().clear();
        if (value == null) return;
        var title = FoodCard.label(messages.text("pay.receipt"), "dish-section-heading");
        title.setId("verified-receipt");
        receipt.getChildren().addAll(title,
                FoodCard.label(messages.text(value.method() == Payment.Method.MPESA
                        ? "pay.mpesaSandbox" : value.method().labelKey()), "dish-description"),
                FoodCard.label(value.id().toString(), "catalog-muted"),
                FoodCard.label(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM).withLocale(locale)
                        .withZone(ZoneId.systemDefault()).format(value.verifiedAt()), "catalog-muted"));
        if (value.method() == Payment.Method.MPESA && value.mpesaReceiptNumber() != null) {
            receipt.getChildren().add(FoodCard.label(messages.text("pay.mpesaReference") + " " + value.mpesaReceiptNumber(),
                    "dish-description"));
        }
        if (value.method() == Payment.Method.MPESA) {
            receipt.getChildren().add(FoodCard.label(mpesaTotals(value.amount(), value.chargedMinor(), messages, locale),
                    "dish-description"));
        }
        if (value.pickupReference() != null) receipt.getChildren().add(
                FoodCard.label(value.pickupReference(), "dish-section-heading"));
        var numbers = java.text.NumberFormat.getIntegerInstance(locale);
        for (var line : value.lines()) {
            var price = line.price();
            receipt.getChildren().add(FoodCard.label(numbers.format(price.quantity()) + " × " + price.name()
                    + "   " + money(price.extendedMinor(), locale), "dish-description"));
            for (var option : price.options()) {
                receipt.getChildren().add(FoodCard.label(option.name() + "   " + money(option.unitAdjustmentMinor(), locale),
                        "catalog-muted"));
            }
        }
        receipt.getChildren().add(FoodCard.label(messages.text("pay.settled") + " " + money(value.amount(), locale), "dish-section-heading"));
    }

    private void updateActions() {
        var attempt = current == null ? null : current.attempt();
        boolean pending = attempt != null && attempt.status() == Payment.Status.PENDING;
        boolean selectable = current != null && !needsRefresh
                && !pending && (attempt == null || attempt.status() != Payment.Status.SUCCEEDED);
        var selected = selectedMethod();
        boolean mobile = selected == Payment.Method.MPESA;
        start.setText(messages.text(mobile ? "pay.sendMpesa" : "pay.start"));
        show(methodPanel, selectable);
        show(phonePanel, selectable && mobile);
        show(mpesaAmounts, selectable && mobile);
        show(balance, !selectable || !mobile);
        if (selectable && mobile) {
            long bill = current.balance().outstanding();
            setMpesaAmounts(mpesaAmounts, bill, Payment.mpesaCharge(bill), messages, locale);
        }
        show(start, selectable);
        cash.setDisable(busy || current == null || !current.balance().canStart(Payment.Method.CASH));
        mpesa.setDisable(busy || current == null || !current.balance().canStart(Payment.Method.MPESA));
        phone.setDisable(busy);
        show(cancel, pending && !attempt.cancellationRequested() && !attempt.cashCollected());
        start.setDisable(busy || current == null || selected == null || !current.balance().canStart(selected)
                || mobile && Payment.kenyanPhone(phone.getText()) == null);
        cancel.setDisable(busy || needsRefresh);
        boolean mobilePending = pending && attempt.method() == Payment.Method.MPESA;
        recovery.setText(mobilePending ? messages.text("pay.mpesaRecovery") : "");
        show(retry, needsRefresh || mobilePending);
        retry.setDisable(busy);
    }

    private static void show(javafx.scene.Node node, boolean visible) {
        node.setVisible(visible);
        node.setManaged(visible);
    }

    static BorderPane paymentLayout(VBox body, FlowPane actions, Window owner) {
        body.getStyleClass().add("assistance-body");
        actions.getStyleClass().add("payment-actions");
        var scroll = new ScrollPane(body);
        scroll.getStyleClass().add("payment-scroll");
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        scroll.setPrefViewportHeight(Math.min(465, Math.max(150, owner.getHeight() - 235)));
        var layout = new BorderPane(scroll);
        layout.setBottom(actions);
        return layout;
    }

    static VBox methodPanel(Messages messages, RadioButton cash, RadioButton mpesa) {
        var cards = new javafx.scene.layout.HBox(10, mpesa, cash);
        var cardWidth = javafx.beans.binding.Bindings.max(90, cards.widthProperty().subtract(10).divide(2).subtract(28));
        styleMethodCard(mpesa, InterfaceIcon.Kind.PHONE, messages.text("pay.mpesaCardHint"), cardWidth);
        styleMethodCard(cash, InterfaceIcon.Kind.COINS, messages.text("pay.cashCardHint"), cardWidth);
        cards.setFillHeight(true);
        return new VBox(7, FoodCard.label(messages.text("pay.chooseMethod"), "payment-field-label"), cards);
    }

    private static void styleMethodCard(RadioButton method, InterfaceIcon.Kind symbol, String hint,
                                        javafx.beans.value.ObservableNumberValue width) {
        var icon = new InterfaceIcon(symbol);
        icon.getStyleClass().add("payment-method-icon");
        var title = FoodCard.label(method.getText(), "payment-method-title");
        var description = FoodCard.label(hint, "payment-method-hint");
        title.setTextAlignment(javafx.scene.text.TextAlignment.CENTER);
        description.setTextAlignment(javafx.scene.text.TextAlignment.CENTER);
        var copy = new VBox(5, icon, title, description);
        copy.setAlignment(javafx.geometry.Pos.CENTER);
        var mark = new javafx.scene.layout.StackPane(new InterfaceIcon(InterfaceIcon.Kind.CHECK));
        mark.getStyleClass().add("payment-method-check");
        mark.setMaxSize(javafx.scene.layout.Region.USE_PREF_SIZE, javafx.scene.layout.Region.USE_PREF_SIZE);
        mark.visibleProperty().bind(method.selectedProperty());
        var graphic = new javafx.scene.layout.StackPane(copy, mark);
        javafx.scene.layout.StackPane.setAlignment(mark, javafx.geometry.Pos.TOP_RIGHT);
        graphic.minWidthProperty().bind(width);
        graphic.prefWidthProperty().bind(width);
        graphic.setMouseTransparent(true);

        method.setAccessibleText(method.getText() + ". " + hint);
        method.setGraphic(graphic);
        method.setPickOnBounds(true);
        method.setContentDisplay(javafx.scene.control.ContentDisplay.GRAPHIC_ONLY);
        method.setAlignment(javafx.geometry.Pos.CENTER);
        method.setMinWidth(0);
        method.setPrefWidth(0);
        method.setMaxWidth(Double.MAX_VALUE);
        method.setPrefHeight(118);
        method.setMaxHeight(118);
        javafx.scene.layout.HBox.setHgrow(method, javafx.scene.layout.Priority.ALWAYS);
        method.getStyleClass().add("payment-method");
    }

    static VBox phonePanel(Messages messages, TextField phone) {
        phone.setNodeOrientation(javafx.geometry.NodeOrientation.LEFT_TO_RIGHT);
        var label = FoodCard.label(messages.text("pay.phone"), "payment-field-label");
        label.setLabelFor(phone);
        return new VBox(5, label, phone);
    }

    static Label paymentMessage(String style) {
        var label = FoodCard.label("", style);
        label.visibleProperty().bind(label.textProperty().isNotEmpty());
        label.managedProperty().bind(label.visibleProperty());
        return label;
    }

    static void setMpesaAmounts(VBox amounts, long bill, long charge, Messages messages, Locale locale) {
        if (bill == charge) {
            amounts.getChildren().setAll(FoodCard.label(messages.text("cart.total") + "  " + money(charge, locale),
                    "payment-charge"));
            return;
        }
        amounts.getChildren().setAll(
                FoodCard.label(messages.text("pay.payable") + "  " + money(bill, locale), "dish-description"),
                FoodCard.label(messages.text("pay.roundingAdjustment") + "  " + money(charge - bill, locale), "dish-description"),
                FoodCard.label(messages.text("pay.mpesaCharge") + "  " + money(charge, locale), "payment-charge"));
    }

    static String mpesaTotals(long bill, long charge, Messages messages, Locale locale) {
        return messages.text("pay.payable") + " " + money(bill, locale) + "\n"
                + messages.text("pay.roundingAdjustment") + " " + money(charge - bill, locale) + "\n"
                + messages.text("pay.mpesaCharge") + " " + money(charge, locale);
    }

    private String money(long minor) { return money(minor, locale); }
    private static String money(long minor, Locale locale) { return MenuText.price(BigDecimal.valueOf(minor, 2), Currency.getInstance("KES"), locale); }
    private Label label(String key, String style) { return FoodCard.label(messages.text(key), style); }
}
