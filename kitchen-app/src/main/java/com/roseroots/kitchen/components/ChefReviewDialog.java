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
        if (actor == null || !actor.allergyReviewer() || !service.writesAvailable()) {
            var notice = new Alert(Alert.AlertType.INFORMATION, "", ButtonType.OK);
            notice.initOwner(owner);
            notice.setHeaderText("Allergy review unavailable");
            var explanation = new Label(actor == null || !actor.allergyReviewer()
                    ? "Sign in as a Chef to record an allergy decision."
                    : "Check the connection and wait for the current action to finish.");
            explanation.setWrapText(true);
            notice.getDialogPane().setContent(explanation);
            StaffDialogs.theme(notice);
            notice.showAndWait();
            return;
        }
        String affected = item.quantity() + (item.quantity() == 1 ? " unit | " : " units | ") + item.name();
        if (approve) {
            var dialog = new Alert(Alert.AlertType.CONFIRMATION, "", ButtonType.OK, ButtonType.CANCEL);
            var ingredients = new Label("Check every affected unit. If you cannot verify the ingredients or control cross-contact, decline the item.");
            ingredients.setWrapText(true);
            ingredients.setMinHeight(javafx.scene.layout.Region.USE_PREF_SIZE);
            var crossContact = new javafx.scene.control.CheckBox(
                    "I verified the ingredients and can control cross-contact for this item.");
            crossContact.setWrapText(true);
            crossContact.setWrapText(true);
            dialog.getDialogPane().setContent(new javafx.scene.layout.VBox(8, ingredients, crossContact));
            dialog.initOwner(owner);
            dialog.setTitle("Approve preparation");
            dialog.setHeaderText(affected);
            StaffDialogs.theme(dialog);
            dialog.getDialogPane().setPrefWidth(Math.min(440, dialog.getDialogPane().getMaxWidth()));
            var approveButton = (Button) dialog.getDialogPane().lookupButton(ButtonType.OK);
            approveButton.setText("Approve");
            approveButton.disableProperty().bind(crossContact.selectedProperty().not());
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
