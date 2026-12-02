package com.roseroots.customer.components;

import com.google.gson.JsonObject;
import com.roseroots.customer.models.Ordering;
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
                && receipt.amount() == checkout.get("amountMinor").getAsLong()
                && checkout.get("pickupReference").getAsString().equals(receipt.pickupReference());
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
        ((Button) pane.lookupButton(ButtonType.CLOSE)).setText(messages.text("assistance.close"));
        UUID session = Ordering.canonicalId(visit.sessionId());
        var amount = FoodCard.label("", "dish-panel-title");
        var status = FoodCard.label("", "dish-description");
        var details = FoodCard.label("", "dish-description");
        var start = CustomerShell.action(messages.text("takeaway.requestCash"), true, () -> {});
        var cancel = CustomerShell.action(messages.text("takeaway.cancelCash"), false, () -> {});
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
        JsonObject[] data = {initial};
        boolean[] busy = {false};
        Runnable render = () -> {
            var snapshot = data[0];
            long minor = snapshot == null ? quote.totals().totalMinor() : snapshot.get("amountMinor").getAsLong();
            amount.setText(MenuText.price(BigDecimal.valueOf(minor, 2), Currency.getInstance("KES"), customer.locale()));
            actions.getChildren().clear();
            if (snapshot == null) {
                status.setText(messages.text("takeaway.payInstruction"));
                actions.getChildren().add(start);
                return;
            }
            String state = snapshot.get("status").getAsString();
            if ("SUCCEEDED".equals(state) && present(snapshot, "pin") && present(snapshot, "receiptProof")
                    && present(snapshot, "orderId") && present(snapshot, "receiptId")) {
                long refundDue = snapshot.get("refundDueMinor").getAsLong();
                status.setText(refundDue == 0 ? messages.text("takeaway.paid")
                        : messages.text("takeaway.refundDue") + " " + MenuText.price(
                                BigDecimal.valueOf(refundDue, 2), Currency.getInstance("KES"), customer.locale()));
                pickup.setText(messages.text("takeaway.pickup") + " " + snapshot.get("pickupReference").getAsString());
                details.setText(messages.text("takeaway.pin") + " " + snapshot.get("pin").getAsString() + "\n"
                        + messages.text("takeaway.keepProof") + "\n"
                        + messages.text("takeaway.receiptProof") + " " + snapshot.get("receiptProof").getAsString());
                actions.getChildren().addAll(receiptButton, next);
            } else {
                pickup.setText("");
                details.setText(messages.text("takeaway.pickup") + " " + snapshot.get("pickupReference").getAsString());
                status.setText(messages.text("CANCELLED".equals(state) ? "orders.status.cancelled"
                        : !"PENDING".equals(state) ? "takeaway.checkoutUnavailable"
                        : snapshot.get("cashCaptured").getAsBoolean() ? "takeaway.cashRecovery"
                        : snapshot.get("cancellationRequested").getAsBoolean() ? "takeaway.cancellationPending"
                        : "takeaway.payInstruction"));
                if ("PENDING".equals(state) && !snapshot.get("cashCaptured").getAsBoolean()) {
                    actions.getChildren().add(cancel);
                } else if ("CANCELLED".equals(state)) {
                    actions.getChildren().add(next);
                }
            }
        };
        java.util.function.Consumer<CompletionStage<JsonObject>> refresh = work -> {
            busy[0] = true;
            actions.setDisable(true);
            work.whenComplete((result, failure) -> Platform.runLater(() -> {
                busy[0] = false;
                if (showing != dialog || customer.terminalSession() != visit) return;
                actions.setDisable(false);
                if (failure != null) {
                    status.setText(messages.text("takeaway.checkoutRetry"));
                    return;
                }
                if (result.has("released") && result.get("released").getAsBoolean()) {
                    dialog.close();
                    released.run();
                    return;
                }
                data[0] = result;
                render.run();
            }));
        };
        receiptButton.setOnAction(event -> {
            var current = data[0];
            if (current == null || !present(current, "receiptId")) return;
            receiptButton.setDisable(true);
            new com.roseroots.customer.services.api.RestPaymentClient(service)
                    .receipt(session, Ordering.canonicalId(current.get("receiptId").getAsString()))
                    .whenComplete((verified, failure) -> Platform.runLater(() -> {
                        receiptButton.setDisable(false);
                        if (showing != dialog || customer.terminalSession() != visit) return;
                        if (failure != null || !receiptMatches(current, verified)) {
                            exportStatus.setText(messages.text("pay.receiptUnavailable"));
                            return;
                        }
                        exportStatus.setText("");
                        var result = TakeawayReceiptPrint.save(verified, settings.brand().name(), messages,
                                customer.locale(), current.get("receiptProof").getAsString());
                        if (!result) exportStatus.setText(messages.text("takeaway.pdfUnavailable"));
                    }));
        });
        start.setOnAction(event -> refresh.accept(service.stageTakeaway(draft, quote.id())
                .exceptionallyCompose(failure -> service.takeawayCheckout(session))));
        cancel.setOnAction(event -> {
            var snapshot = data[0];
            refresh.accept(service.cancelTakeaway(session, Ordering.canonicalId(snapshot.get("paymentId").getAsString()),
                    snapshot.get("version").getAsLong()).handle((result, failure) -> result)
                    .thenCompose(result -> service.takeawayCheckout(session)));
        });
        next.setOnAction(event -> {
            if ("CANCELLED".equals(data[0].get("status").getAsString())) {
                var payments = new com.roseroots.customer.services.api.RestPaymentClient(service);
                refresh.accept(payments.startNewCustomer(session).thenApply(closed -> {
                    var result = new JsonObject();
                    result.addProperty("released", closed);
                    return result;
                }));
            } else refresh.accept(service.releaseTakeaway(session));
        });
        var poll = new Timeline(new KeyFrame(Duration.seconds(3), event -> {
            if (!busy[0] && data[0] != null) refresh.accept(service.takeawayCheckout(session));
        }));
        poll.setCycleCount(Timeline.INDEFINITE);
        dialog.setOnHidden(event -> {
            poll.stop();
            showing = null;
        });
        render.run();
        dialog.show();
        poll.play();
    }
}