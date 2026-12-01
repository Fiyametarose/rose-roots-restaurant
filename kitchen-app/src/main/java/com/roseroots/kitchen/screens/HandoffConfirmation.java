package com.roseroots.kitchen.screens;

import com.roseroots.kitchen.components.StaffDialogs;
import com.roseroots.kitchen.model.Ticket;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.VBox;
import javafx.stage.Window;

final class HandoffConfirmation {
    private HandoffConfirmation() {}

    static void show(Window owner, Ticket ticket, Runnable confirm) {
        if (ticket.readyQuantity() == 0) {
            explain(owner, "No cleared, ready units are available to hand off.");
            return;
        }
        boolean takeaway = ticket.type() == Ticket.Type.TAKEAWAY;
        String action = takeaway ? "Confirm collected" : "Confirm served";
        var dialog = new Alert(Alert.AlertType.CONFIRMATION, "", ButtonType.OK, ButtonType.CANCEL);
        dialog.initOwner(owner);
        dialog.setTitle(action);
        dialog.setHeaderText((takeaway ? "Takeaway pickup" : "Dine-in service") + " | " + ticket.displayReference());
        var lines = new VBox(8, wrapping(ticket.destination()),
                wrapping((takeaway ? "Verify the pickup reference" : "Verify the table")
                        + " before handing over only the ready units."));
        for (var item : ticket.items()) {
            int ready = item.readyQuantity();
            if (ready > 0) {
                lines.getChildren().add(wrapping(ready + " of " + item.quantity() + " x " + item.name()
                        + " | Ready to " + (takeaway ? "collect" : "serve")));
            } else if (item.status() == Ticket.Status.CANCELLED) {
                lines.getChildren().add(wrapping(item.quantity() + " x " + item.name() + " | Cancelled. Do not hand off."));
            } else if (item.handedOffQuantity() > 0) {
                lines.getChildren().add(wrapping(item.handedOffQuantity() + " x " + item.name() + " | Already handed off"));
            } else if (item.server() != null && "DECLINED".equals(item.server().allergyReviewStatus())) {
                lines.getChildren().add(wrapping(item.quantity() + " x " + item.name()
                        + " | Declined for allergy safety. Do not hand off."));
            } else if (item.server() != null && "PENDING_ALLERGY_REVIEW".equals(item.server().allergyReviewStatus())) {
                lines.getChildren().add(wrapping(item.quantity() + " x " + item.name()
                        + " | On allergy hold. Do not hand off."));
            } else if (item.status() != Ticket.Status.READY) {
                lines.getChildren().add(wrapping(item.quantity() + " x " + item.name()
                        + " | Not ready. It will remain in preparation."));
            }
        }
        lines.getChildren().add(wrapping("Only the ready units will be recorded as "
                + (takeaway ? "COLLECTED" : "SERVED") + ". Other units remain in preparation."));
        var scroll = new ScrollPane(lines);
        scroll.setFitToWidth(true);
        scroll.setPrefViewportHeight(225);
        scroll.setAccessibleText("Handoff order details");
        dialog.getDialogPane().setContent(scroll);
        var accept = (Button) dialog.getDialogPane().lookupButton(ButtonType.OK);
        accept.setText(takeaway ? "Collect" : "Serve");
        accept.setMinWidth(javafx.scene.layout.Region.USE_PREF_SIZE);
        accept.setDefaultButton(false);
        var cancel = (Button) dialog.getDialogPane().lookupButton(ButtonType.CANCEL);
        StaffDialogs.theme(dialog);
        dialog.getDialogPane().setPrefWidth(Math.min(440, dialog.getDialogPane().getMaxWidth()));
        // A window-level Enter shortcut must never record collection. Space still activates a focused button.
        dialog.getDialogPane().addEventFilter(javafx.scene.input.KeyEvent.KEY_PRESSED, event -> {
            if (event.getCode() == javafx.scene.input.KeyCode.ENTER) event.consume();
        });
        dialog.setOnShown(event -> cancel.requestFocus());
        dialog.showAndWait().filter(ButtonType.OK::equals).ifPresent(result -> confirm.run());
    }

    static void explain(Window owner, String text) {
        var dialog = new Alert(Alert.AlertType.INFORMATION, "", ButtonType.OK);
        dialog.initOwner(owner);
        dialog.setTitle("Handoff unavailable");
        dialog.setHeaderText("Handoff unavailable");
        dialog.getDialogPane().setContent(wrapping(text));
        StaffDialogs.theme(dialog);
        dialog.showAndWait();
    }

    private static Label wrapping(String text) {
        var label = new Label(text);
        label.setWrapText(true);
        return label;
    }
}
