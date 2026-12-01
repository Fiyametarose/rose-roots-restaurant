package com.roseroots.kitchen.components;

import com.roseroots.kitchen.model.Ticket.Item;
import com.roseroots.kitchen.service.http.SpringBootKitchenService;
import javafx.beans.binding.Bindings;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Label;
import javafx.scene.control.TextInputDialog;
import javafx.stage.Window;

public final class ChefReviewDialog {
    private ChefReviewDialog() {}

    public static void show(Window owner, SpringBootKitchenService service, long ticketId, Item item, boolean approve) {
        var actor = service.signedInStaff();
        if (actor == null || !actor.allergyReviewer() || !service.writesAvailable()) return;
        String affected = item.quantity() + " units | " + item.name();
        if (approve) {
            var dialog = new Alert(Alert.AlertType.CONFIRMATION, "", ButtonType.OK, ButtonType.CANCEL);
            var ingredients = new Label("Check the ingredients for every affected unit.");
            ingredients.setWrapText(true);
            var crossContact = new Label("Confirm cross-contact can be controlled before approving.");
            crossContact.setWrapText(true);
            dialog.getDialogPane().setContent(new javafx.scene.layout.VBox(8, ingredients, crossContact));
            dialog.initOwner(owner);
            dialog.setTitle("Approve preparation");
            dialog.setHeaderText(affected);
            StaffDialogs.theme(dialog);
            dialog.getDialogPane().setPrefWidth(Math.min(440, dialog.getDialogPane().getMaxWidth()));
            ((Button) dialog.getDialogPane().lookupButton(ButtonType.OK)).setText("Approve");
            StaffDialogs.destructive(dialog, ButtonType.OK);
            if (dialog.showAndWait().orElse(null) == ButtonType.OK && actor == service.signedInStaff()) {
                service.reviewAllergy(ticketId, item, true, "");
            }
        } else {
            var dialog = new TextInputDialog();
            dialog.initOwner(owner);
            dialog.setTitle("Decline for allergy safety");
            dialog.setHeaderText(affected);
            dialog.setContentText("Private reason for decline");
            dialog.getEditor().setAccessibleText("Private reason for allergy decline");
            var submit = (Button) dialog.getDialogPane().lookupButton(ButtonType.OK);
            submit.setText("Decline");
            submit.disableProperty().bind(Bindings.createBooleanBinding(() -> {
                String text = dialog.getEditor().getText().strip();
                return text.isBlank() || text.length() > 240;
            }, dialog.getEditor().textProperty()));
            StaffDialogs.theme(dialog);
            StaffDialogs.destructive(dialog, ButtonType.OK);
            dialog.showAndWait().filter(reason -> actor == service.signedInStaff())
                    .ifPresent(reason -> service.reviewAllergy(ticketId, item, false, reason.strip()));
        }
    }
}
