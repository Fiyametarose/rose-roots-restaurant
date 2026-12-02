package com.roseroots.customer.components;

import com.google.gson.JsonObject;
import com.roseroots.customer.models.Ordering;
import com.roseroots.customer.models.Payment;
import com.roseroots.customer.services.api.RestPaymentClient;
import com.roseroots.customer.state.PaymentCheckout;
import com.roseroots.customer.models.TerminalSession;
import com.roseroots.customer.services.api.SpringBootOrderService;
import com.roseroots.customer.state.CustomerState;
import com.roseroots.customer.utils.MenuText;
import com.roseroots.customer.utils.Messages;
import java.math.BigDecimal;
import java.util.Currency;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import javafx.animation.KeyFrame;
import javafx.animation.PauseTransition;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Dialog;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.VBox;
import javafx.stage.Window;
import javafx.util.Duration;

public final class TakeawayPaymentDialog {
    private final Window owner;
    private final CustomerState customer;
    private final SpringBootOrderService service;
    private final Runnable released;
    private final com.roseroots.customer.services.RestaurantSettings settings;
    private Dialog<Void> showing;

    public TakeawayPaymentDialog(Window owner, CustomerState customer, SpringBootOrderService service,
                                 com.roseroots.customer.services.RestaurantSettings settings, Runnable released) {
        this.owner = owner;
        this.customer = customer;
        this.service = service;
        this.released = released;
        this.settings = settings;
    }

    private static boolean present(JsonObject value, String key) {
        return value.has(key) && !value.get(key).isJsonNull();
    }

    static boolean receiptMatches(JsonObject checkout, com.roseroots.customer.models.Payment.Receipt receipt) {
        return receipt != null && "SUCCEEDED".equals(checkout.get("status").getAsString())
                && receipt.sessionId().toString().equals(checkout.get("sessionId").getAsString())
                && receipt.id().toString().equals(checkout.get("receiptId").getAsString())
                && receipt.paymentId().toString().equals(checkout.get("paymentId").getAsString())
                && receipt.method() == checkoutMethod(checkout)
                && receipt.amount() == checkout.get("amountMinor").getAsLong()
                && checkout.get("pickupReference").getAsString().equals(receipt.pickupReference());
    }

    private static Payment.Method checkoutMethod(JsonObject checkout) {
        return checkout == null || !present(checkout, "method") ? Payment.Method.CASH
                : Payment.Method.valueOf(checkout.get("method").getAsString());
    }

    private static boolean paidConfirmation(JsonObject checkout) {
        return checkout != null && "SUCCEEDED".equals(checkout.get("status").getAsString())
                && present(checkout, "pin") && present(checkout, "receiptProof")
                && present(checkout, "orderId") && present(checkout, "receiptId");
    }

    public void resume() {
        var visit = customer.terminalSession();
        if (showing != null || visit == null || !visit.takeawayPaymentFirst()) return;
        UUID id = Ordering.canonicalId(visit.sessionId());
        service.takeawayCheckout(id).whenComplete((data, failure) -> Platform.runLater(() -> {
            if (failure == null && customer.terminalSession() == visit && showing == null) open(visit, data, null, null);
        }));
    }

    public void start(Ordering.Draft draft, Ordering.Quote quote) {
        var visit = customer.terminalSession();
        if (showing == null && visit != null && visit.takeawayPaymentFirst()) open(visit, null, draft, quote);
    }

    private void open(TerminalSession visit, JsonObject initial, Ordering.Draft draft, Ordering.Quote quote) {
        var messages = new Messages(customer.locale());
        var dialog = new Dialog<Void>();
        showing = dialog;
        dialog.initOwner(owner);
        dialog.setTitle(messages.text("takeaway.payment"));
        var pane = dialog.getDialogPane();
        pane.getStylesheets().add(getClass().getResource("/styles/theme.css").toExternalForm());
        pane.getStyleClass().add("assistance-dialog");
        messages.applyDirection(pane);
        if ("am".equals(messages.language())) pane.getStyleClass().add("ethiopic");
        pane.setPrefWidth(Math.min(460, owner.getWidth() - 24));
        pane.getButtonTypes().add(ButtonType.CLOSE);
        var close = (Button) pane.lookupButton(ButtonType.CLOSE);
        close.setText(messages.text("assistance.close"));
        UUID session = Ordering.canonicalId(visit.sessionId());
        var amount = FoodCard.label("", "dish-panel-title");
        var status = FoodCard.label("", "dish-description");
        var details = FoodCard.label("", "dish-description");
        var start = CustomerShell.action(messages.text("takeaway.requestCash"), true, () -> {});
        var cancel = CustomerShell.action(messages.text("takeaway.cancelCash"), false, () -> {});
        var finish = CustomerShell.action(messages.text("takeaway.finish"), true, () -> {});
        var next = CustomerShell.action(messages.text("session.newCustomer"), true, () -> {});
        var pickup = FoodCard.label("", "dish-name");
        pickup.visibleProperty().bind(pickup.textProperty().isNotEmpty());
        pickup.managedProperty().bind(pickup.visibleProperty());
        var exportStatus = FoodCard.label("", "catalog-muted");
        var actions = new FlowPane(8, 6);
        var content = new VBox(10, pickup, amount, status, details, actions, exportStatus);
        var receiptButton = CustomerShell.action(messages.text("takeaway.savePdf"), false, () -> {});
        var scroll = new javafx.scene.control.ScrollPane(content);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(javafx.scene.control.ScrollPane.ScrollBarPolicy.NEVER);
        scroll.setPrefViewportHeight(Math.min(320, Math.max(130, owner.getHeight() - 135)));
        pane.setContent(scroll);
        var cash = new javafx.scene.control.RadioButton(messages.text("pay.methodCash"));
        var mpesa = new javafx.scene.control.RadioButton(messages.text("pay.methodMpesa"));
        var methods = new javafx.scene.control.ToggleGroup();
        cash.setToggleGroup(methods);
        mpesa.setToggleGroup(methods);
        cash.setSelected(true);
        var phone = new javafx.scene.control.TextField();
        phone.setPromptText(messages.text("pay.phone"));
        phone.setAccessibleText(messages.text("pay.phone"));
        var choices = new FlowPane(10, 6, cash, mpesa);
        var payments = new RestPaymentClient(service);
        content.getChildren().addAll(4, java.util.List.of(choices, phone));
        phone.visibleProperty().bind(choices.visibleProperty().and(mpesa.selectedProperty()));
        phone.managedProperty().bind(phone.visibleProperty());
        choices.managedProperty().bind(choices.visibleProperty());
        mpesa.setDisable(quote == null || quote.totals().totalMinor() <= 0);
        JsonObject[] data = {initial};
        Runnable updateMethod = () -> {
            if (data[0] == null) {
                long bill = quote.totals().totalMinor();
                status.setText(mpesa.isSelected() ? PaymentDialog.mpesaTotals(bill, Payment.mpesaCharge(bill),
                        messages, customer.locale()) : messages.text("takeaway.payInstruction"));
            }
            start.setText(messages.text(mpesa.isSelected() ? "pay.sendMpesa" : "takeaway.requestCash"));
            start.setDisable(mpesa.isSelected() && Payment.kenyanPhone(phone.getText()) == null);
        };
        methods.selectedToggleProperty().addListener(ignored -> updateMethod.run());
        phone.textProperty().addListener(ignored -> updateMethod.run());
        updateMethod.run();
        boolean[] busy = {false};
        boolean[] awaitingCheckout = {false};
        boolean[] releasedByServer = {false};
        var inactivity = new PauseTransition(Duration.seconds(60));
        close.managedProperty().bind(close.visibleProperty());
        dialog.setOnCloseRequest(event -> {
            if (paidConfirmation(data[0]) && !releasedByServer[0]) event.consume();
        });
        pane.addEventFilter(javafx.scene.input.InputEvent.ANY, event -> {
            if (paidConfirmation(data[0]) && !receiptButton.isDisabled()) inactivity.playFromStart();
        });
        Runnable render = () -> {
            var snapshot = data[0];
            long minor = snapshot == null ? quote.totals().totalMinor() : snapshot.get("amountMinor").getAsLong();
            amount.setText(MenuText.price(BigDecimal.valueOf(minor, 2), Currency.getInstance("KES"), customer.locale()));
            actions.getChildren().clear();
            choices.setVisible(snapshot == null);
            if (snapshot == null) {
                updateMethod.run();
                actions.getChildren().add(start);
                return;
            }
            phone.clear();
            String state = snapshot.get("status").getAsString();
            var method = checkoutMethod(snapshot);
            if (paidConfirmation(snapshot)) {
                close.setVisible(false);
                if (inactivity.getStatus() != javafx.animation.Animation.Status.RUNNING) inactivity.playFromStart();
                long refundDue = snapshot.get("refundDueMinor").getAsLong();
                status.setText(refundDue == 0 ? messages.text("takeaway.paid")
                        : messages.text(method == Payment.Method.MPESA ? "pay.mpesaRefundPending" : "takeaway.refundDue") + " " + MenuText.price(
                                BigDecimal.valueOf(refundDue, 2), Currency.getInstance("KES"), customer.locale()));
                pickup.setText(messages.text("takeaway.pickup") + " " + snapshot.get("pickupReference").getAsString());
                details.setText(messages.text(method.labelKey()) + "\n" + messages.text("takeaway.pin") + " " + snapshot.get("pin").getAsString() + "\n"
                        + messages.text("takeaway.keepProof") + "\n"
                        + messages.text("takeaway.receiptProof") + " " + snapshot.get("receiptProof").getAsString());
                actions.getChildren().addAll(receiptButton, finish);
            } else {
                close.setVisible(true);
                inactivity.stop();
                pickup.setText("");
                details.setText(messages.text("takeaway.pickup") + " " + snapshot.get("pickupReference").getAsString());
                status.setText(messages.text(switch (state) {
                    case "CANCELLED" -> "orders.status.cancelled";
                    case "FAILED" -> method == Payment.Method.MPESA ? "pay.mpesaFailed" : "pay.failed";
                    case "PENDING" -> snapshot.get("cashCaptured").getAsBoolean() ? "takeaway.cashRecovery"
                            : snapshot.get("cancellationRequested").getAsBoolean() ? method == Payment.Method.MPESA ? "pay.mpesaCancelRequested" : "takeaway.cancellationPending"
                            : method == Payment.Method.MPESA ? "pay.mpesaPending" : "takeaway.payInstruction";
                    default -> "takeaway.checkoutUnavailable";
                }));
                if ("PENDING".equals(state) && !snapshot.get("cashCaptured").getAsBoolean()
                        && !snapshot.get("cancellationRequested").getAsBoolean()) {
                    actions.getChildren().add(cancel);
                } else if ("CANCELLED".equals(state) || "FAILED".equals(state)) {
                    actions.getChildren().add(next);
                }
            }
        };
        java.util.function.Consumer<CompletionStage<JsonObject>> refresh = work -> {
            busy[0] = true;
            actions.setDisable(true);
            choices.setDisable(true);
            phone.setDisable(true);
            work.whenComplete((result, failure) -> Platform.runLater(() -> {
                busy[0] = false;
                if (showing != dialog || customer.terminalSession() != visit) return;
                actions.setDisable(false);
                if (failure != null) {
                    var problem = PaymentCheckout.root(failure);
                    String code = problem instanceof com.roseroots.customer.services.OrderService.Problem rejected
                            ? rejected.code() : "";
                    boolean rejected = data[0] == null && (code.equals("PAYMENT_METHOD_UNAVAILABLE")
                            || code.equals("MPESA_WHOLE_SHILLINGS_REQUIRED") || code.equals("BAD_REQUEST")
                            || code.equals("QUOTE_EXPIRED") || code.equals("PRICE_CHANGED"));
                    if (rejected) awaitingCheckout[0] = false;
                    choices.setDisable(awaitingCheckout[0]);
                    phone.setDisable(awaitingCheckout[0]);
                    status.setText(messages.text(switch (code) {
                        case "PAYMENT_METHOD_UNAVAILABLE" -> "pay.mpesaUnavailable";
                        case "MPESA_WHOLE_SHILLINGS_REQUIRED" -> "pay.mpesaWhole";
                        default -> awaitingCheckout[0] ? "pay.uncertain" : "takeaway.checkoutRetry";
                    }));
                    return;
                }
                if (result.has("released") && result.get("released").getAsBoolean()) {
                    releasedByServer[0] = true;
                    dialog.close();
                    released.run();
                    return;
                }
                awaitingCheckout[0] = false;
                data[0] = result;
                render.run();
            }));
        };
        Runnable finishPaid = () -> {
            if (!paidConfirmation(data[0]) || showing != dialog || customer.terminalSession() != visit) return;
            if (busy[0] || receiptButton.isDisabled()) {
                inactivity.playFromStart();
                return;
            }
            inactivity.playFromStart();
            refresh.accept(service.releaseTakeaway(session));
        };
        finish.setOnAction(event -> finishPaid.run());
        inactivity.setOnFinished(event -> finishPaid.run());
        receiptButton.setOnAction(event -> {
            var current = data[0];
            if (current == null || !present(current, "receiptId")) return;
            inactivity.stop();
            receiptButton.setDisable(true);
            finish.setDisable(true);
            payments.receipt(session, Ordering.canonicalId(current.get("receiptId").getAsString()))
                    .whenComplete((verified, failure) -> Platform.runLater(() -> {
                        if (showing != dialog || customer.terminalSession() != visit) return;
                        try {
                            if (failure != null || !receiptMatches(current, verified)) {
                                exportStatus.setText(messages.text("pay.receiptUnavailable"));
                                return;
                            }
                            exportStatus.setText("");
                            var result = TakeawayReceiptPrint.save(verified, settings.brand().name(), messages,
                                    customer.locale(), current.get("receiptProof").getAsString());
                            if (!result) exportStatus.setText(messages.text("takeaway.pdfUnavailable"));
                        } finally {
                            receiptButton.setDisable(false);
                            finish.setDisable(false);
                            inactivity.playFromStart();
                        }
                    }));
        });
        start.setOnAction(event -> {
            if (busy[0]) return;
            var method = mpesa.isSelected() ? Payment.Method.MPESA : Payment.Method.CASH;
            var number = method == Payment.Method.MPESA ? Payment.kenyanPhone(phone.getText()) : null;
            awaitingCheckout[0] = true;
            refresh.accept(service.stageTakeaway(draft, quote.id(), method, number)
                    .exceptionallyCompose(failure -> service.takeawayCheckout(session)
                            .exceptionallyCompose(missing -> java.util.concurrent.CompletableFuture.failedFuture(failure))));
        });
        cancel.setOnAction(event -> {
            var snapshot = data[0];
            refresh.accept(service.cancelTakeaway(session, Ordering.canonicalId(snapshot.get("paymentId").getAsString()),
                    snapshot.get("version").getAsLong()).handle((result, failure) -> result)
                    .thenCompose(result -> service.takeawayCheckout(session)));
        });
        next.setOnAction(event -> {
            if (java.util.Set.of("CANCELLED", "FAILED").contains(data[0].get("status").getAsString())) {
                refresh.accept(payments.startNewCustomer(session).thenApply(closed -> {
                    var result = new JsonObject();
                    result.addProperty("released", closed);
                    return result;
                }));
            } else refresh.accept(service.releaseTakeaway(session));
        });
        var poll = new Timeline(new KeyFrame(Duration.seconds(3), event -> {
            if (busy[0] || receiptButton.isDisabled()) return;
            var snapshot = data[0];
            if (snapshot != null && checkoutMethod(snapshot) == Payment.Method.MPESA
                    && "PENDING".equals(snapshot.get("status").getAsString())) {
                refresh.accept(payments.reconcile(session, Ordering.canonicalId(snapshot.get("paymentId").getAsString()))
                        .thenCompose(result -> service.takeawayCheckout(session)));
            } else if (snapshot != null || awaitingCheckout[0]) {
                refresh.accept(service.takeawayCheckout(session));
            }
        }));
        poll.setCycleCount(Timeline.INDEFINITE);
        dialog.setOnHidden(event -> {
            poll.stop();
            inactivity.stop();
            showing = null;
        });
        render.run();
        dialog.show();
        poll.play();
    }
}