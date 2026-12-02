package com.roseroots.kitchen.components;

import com.roseroots.kitchen.model.Ticket;
import java.util.stream.Collectors;
import javafx.scene.control.Label;

public final class PackagingLabel {
    private PackagingLabel() {}

    public static String split(int total, int packed) {
        return (total - packed) + " × SERVE ON PLATE  |  " + packed + " × PACK FOR TAKEAWAY";
    }

    public static String plan(Ticket ticket) {
        return ticket.items().stream().filter(item -> item.status() != Ticket.Status.CANCELLED)
                .map(item -> item.name() + ": " + split(item.quantity(), item.packagedQuantity()))
                .collect(Collectors.joining("\n"));
    }

    public static Label label(String text) {
        var label = new Label(text);
        label.setWrapText(true);
        label.getStyleClass().add("packaging-plan");
        return label;
    }
}
