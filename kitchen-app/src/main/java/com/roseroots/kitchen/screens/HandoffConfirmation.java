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
        if (ticket.status() != Ticket.Status.READY
                || ticket.items().stream().noneMatch(item -> item.status() == Ticket.Status.READY)
                || ticket.items().stream().anyMatch(item -> item.status() != Ticket.Status.READY
                    && item.status() != Ticket.Status.CANCELLED)) {
            explain(owner, "Wait until every eligible item is ready and any allergy hold is resolved.");
            return;
        }
        boolean takeaway = ticket.type() == Ticket.Type.TAKEAWAY;
        String action = takeaway ? "Confirm collected" : "Confirm served";
        var dialog = new Alert(Alert.AlertType.CONFIRMATION, "", ButtonType.OK, ButtonType.CANCEL);
        dialog.initOwner(owner);
        dialog.setTitle(action);
        dialog.setHeaderText((takeaway ? "Takeaway pickup" : "Dine-in service") + " | " + ticket.displayReference());
        var lines = new VBox(8, wrapping(ticket.destination()),
                wrapping(takeaway ? "Verify the pickup reference before handing over the ready items."
                        : "Verify the table before handing over the ready items."));
        for (var item : ticket.items()) {
            String state = item.status() == Ticket.Status.READY ? "Ready"
                    : "DECLINED".equals(item.server().allergyReviewStatus())
                        ? "Declined for allergy safety. Do not hand off." : "Cancelled. Do not hand off.";
            lines.getChildren().add(wrapping(item.quantity() + " x " + item.name() + " | " + state));
        }
        lines.getChildren().add(wrapping("Records " + (takeaway ? "COLLECTED" : "SERVED") + " for this order."));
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
