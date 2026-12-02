package com.roseroots.customer.app;

import com.roseroots.customer.models.Ordering;
import com.roseroots.customer.models.TerminalSession;
import com.roseroots.customer.services.OrderService;
import com.roseroots.customer.services.api.RestPaymentClient;
import com.roseroots.customer.state.CustomerState;
import com.roseroots.customer.state.OrderConfirmation;
import com.roseroots.customer.utils.Messages;
import javafx.application.Platform;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar.ButtonData;
import javafx.scene.control.ButtonType;
import javafx.scene.layout.StackPane;
import javafx.stage.Stage;

final class CustomerReset {
    private final Stage owner;
    private final StackPane content;
    private final CustomerState state;
    private final RestPaymentClient payments;
    private final OrderConfirmation confirmation;
    private final Runnable cleaned;
    private final Runnable orders;
    private boolean busy;

    CustomerReset(Stage owner, StackPane content, CustomerState state, RestPaymentClient payments,
                  OrderConfirmation confirmation, Runnable cleaned, Runnable orders) {
        this.owner = owner;
        this.content = content;
        this.state = state;
        this.payments = payments;
        this.confirmation = confirmation;
        this.cleaned = cleaned;
        this.orders = orders;
    }

    void request() {
        if (busy) return;
        var messages = new Messages(state.locale());
        if (confirmation.busy() || confirmation.unresolved()) {
            alert(messages, Alert.AlertType.INFORMATION, "orders.finishLocalWork", ButtonType.OK).showAndWait();
            return;
        }
        var session = state.terminalSession();
        busy = true;
        var cancel = new ButtonType(messages.text("catalog.cancelFilters"), ButtonData.CANCEL_CLOSE);
        var discard = new ButtonType(messages.text("session.newCustomer"), ButtonData.OK_DONE);
        var confirm = alert(messages, Alert.AlertType.CONFIRMATION, "session.resetConfirm", cancel, discard);
        ((Button) confirm.getDialogPane().lookupButton(discard)).setDefaultButton(false);
        confirm.getDialogPane().lookupButton(discard).getStyleClass().add("dialog-destructive");
        if (confirm.showAndWait().orElse(cancel) != discard
                || state.terminalSession() != session || confirmation.busy() || confirmation.unresolved()) {
            busy = false;
            return;
        }
        if (session != null && (session.status() == TerminalSession.Status.LOCAL_DRAFT || session.device().demo())) {
            busy = false;
            cleaned.run();
            return;
        }
        if (payments == null || session == null || session.sessionId() == null) {
            busy = false;
            alert(messages, Alert.AlertType.INFORMATION, "session.resetRetry", ButtonType.OK).showAndWait();
            return;
        }
        content.setDisable(true);
        payments.startNewCustomer(Ordering.canonicalId(session.sessionId())).whenComplete((closed, failure) ->
                Platform.runLater(() -> {
                    content.setDisable(false);
                    busy = false;
                    if (state.terminalSession() != session) return;
                    if (failure == null && Boolean.TRUE.equals(closed)) {
                        cleaned.run();
                        return;
                    }
                    Throwable cause = failure;
                    while (cause instanceof java.util.concurrent.CompletionException && cause.getCause() != null) {
                        cause = cause.getCause();
                    }
                    String code = cause instanceof OrderService.Problem problem ? problem.code() : "";
                    String key = switch (code) {
                        case "RESET_CANCEL_ITEMS" -> "session.resetCancelItems";
                        case "RESET_PREPARING" -> "session.resetPreparing";
                        case "HANDOFF_REQUIRED" -> "orders.finishHandoff";
                        case "USE_FINISH_VISIT" -> "session.resetFinishVisit";
                        case "PAYMENT_PENDING", "OUTSTANDING_BALANCE", "VISIT_NOT_COMPLETE" -> "orders.finishBlocked";
                        default -> "session.resetRetry";
                    };
                    var myOrders = new ButtonType(messages.text("orders.title"), ButtonData.OK_DONE);
                    if (alert(messages, Alert.AlertType.INFORMATION, key, cancel, myOrders)
                            .showAndWait().orElse(cancel) == myOrders) orders.run();
                }));
    }

    private Alert alert(Messages messages, Alert.AlertType type, String key, ButtonType... buttons) {
        var dialog = new Alert(type, messages.text(key), buttons);
        dialog.initOwner(owner);
        dialog.setTitle(messages.text("session.newCustomer"));
        dialog.setHeaderText(null);
        var pane = dialog.getDialogPane();
        pane.getStylesheets().add(getClass().getResource("/styles/theme.css").toExternalForm());
        pane.getStyleClass().add("assistance-dialog");
        if ("am".equals(messages.language())) pane.getStyleClass().add("ethiopic");
        messages.applyDirection(pane);
        return dialog;
    }
}