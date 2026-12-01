package com.roseroots.kitchen.components;

import java.math.BigDecimal;
import java.util.Optional;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.scene.layout.VBox;
import javafx.stage.Window;

public final class CashCollectionDialog {
    private CashCollectionDialog() {}

    public static String money(long minor) {
        return "KSh " + BigDecimal.valueOf(minor, 2).toPlainString();
    }

    public static Optional<Long> show(Window owner, String reference, long due) {
        var dialog = new Dialog<ButtonType>();
        dialog.initOwner(owner);
        dialog.setTitle("Record cash collection");
        dialog.setHeaderText(reference);
        var input = new TextField();
        input.setAccessibleText("Cash received in shillings");
        input.setPromptText("Amount received in KSh");
        var change = new Label();
        change.setWrapText(true);
        var note = new Label("Record after taking cash and returning change.");
        note.setWrapText(true);
        dialog.getDialogPane().setContent(new VBox(8, new Label("Amount due  " + money(due)),
                new Label("Cash received in KSh"), input, change, note,
                new Label("A Manager must verify this payment.")));
        dialog.getDialogPane().getButtonTypes().setAll(ButtonType.OK, ButtonType.CANCEL);
        var save = (javafx.scene.control.Button) dialog.getDialogPane().lookupButton(ButtonType.OK);
        save.setText("Record cash");
        Runnable validate = () -> {
            var amount = parse(input.getText());
            boolean sufficient = amount.isPresent() && amount.get() >= due;
            save.setDisable(!sufficient);
            change.setText(sufficient ? "Change to return  " + money(amount.get() - due) :
                    "Enter cash received at least equal to the amount due.");
        };
        input.textProperty().addListener((property, before, after) -> validate.run());
        validate.run();
        StaffDialogs.theme(dialog);
        dialog.getDialogPane().setPrefWidth(Math.min(430, dialog.getDialogPane().getMaxWidth()));
        save.setDefaultButton(false);
        return dialog.showAndWait().filter(ButtonType.OK::equals).flatMap(result -> parse(input.getText()));
    }

    static Optional<Long> parse(String input) {
        String amount = input.strip();
        if (!amount.matches("[0-9]{1,14}([.][0-9]{1,2})?")) return Optional.empty();
        long minor = new BigDecimal(amount).movePointRight(2).longValueExact();
        return minor > 0 && minor <= 9_007_199_254_740_991L ? Optional.of(minor) : Optional.empty();
    }
}
