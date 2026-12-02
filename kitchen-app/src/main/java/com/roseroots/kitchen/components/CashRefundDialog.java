package com.roseroots.kitchen.components;

import com.google.gson.JsonObject;
import java.util.Optional;
import javafx.scene.control.Alert;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.TextField;
import javafx.scene.layout.VBox;
import javafx.stage.Window;

public final class CashRefundDialog {
    private CashRefundDialog() {}

    public static Optional<JsonObject> confirm(Window owner, String summary, boolean mpesa) {
        var dialog = new Alert(Alert.AlertType.CONFIRMATION, summary
                + "\nConfirm only after physically returning the exact amount.", ButtonType.CANCEL, ButtonType.OK);
        dialog.initOwner(owner);
        StaffDialogs.theme(dialog);
        StaffDialogs.destructive(dialog, ButtonType.OK);
        var reason = new TextField();
        if (mpesa) {
            dialog.setTitle("Refund in Cash");
            reason.setPromptText("Cash payout reason");
            reason.setAccessibleText("Cash payout reason");
            var handedOver = new CheckBox("I handed the exact amount to the customer in cash.");
            handedOver.setWrapText(true);
            var explanation = new javafx.scene.control.Label(summary
                    + "\nThis records a cash payout. The original M-Pesa payment remains settled.");
            explanation.setWrapText(true);
            dialog.getDialogPane().setContent(new VBox(10, explanation, reason, handedOver));
            dialog.getDialogPane().lookupButton(ButtonType.OK).disableProperty().bind(
                    javafx.beans.binding.Bindings.createBooleanBinding(
                            () -> reason.getText().isBlank() || reason.getText().strip().length() > 240
                                    || !handedOver.isSelected(), reason.textProperty(), handedOver.selectedProperty()));
        }
        return dialog.showAndWait().filter(ButtonType.OK::equals).map(ignored -> {
            var body = new JsonObject();
            if (mpesa) {
                body.addProperty("reason", reason.getText().strip());
                body.addProperty("cashHandedOver", true);
            }
            return body;
        });
    }
}
