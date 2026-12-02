package com.roseroots.admin;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import javafx.scene.Node;
import javafx.scene.control.Label;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.Pane;
import javafx.scene.layout.VBox;
import static com.roseroots.admin.CatalogControls.*;
import static com.roseroots.admin.OperationsPresentation.*;

final class OperationsDetails extends VBox {
    private final JsonObject detail;
    private final JsonObject order;
    private final String currency;
    private final java.util.function.BiConsumer<String, String> recover;

    OperationsDetails(JsonObject detail, Runnable scrollToTop, java.util.function.BiConsumer<String, String> recover, Runnable audit,
                      javafx.beans.property.BooleanProperty paymentsSelected) {
        super(14);
        this.detail = detail;
        this.recover = recover;
        order = object(detail, "order");
        currency = text(detail, "currency");
        var area = new VBox(paymentsSelected.get() ? paymentDetails() : orderDetails(audit));
        ToggleGroup tabs = new ToggleGroup();
        ToggleButton summary = tab("Order details", tabs, () -> {
            paymentsSelected.set(false);
            area.getChildren().setAll(orderDetails(audit));
            scrollToTop.run();
        });
        ToggleButton payments = tab("Payment details", tabs, () -> {
            paymentsSelected.set(true);
            area.getChildren().setAll(paymentDetails());
            scrollToTop.run();
        });
        var auditTab = tab("Operational audit", tabs, () -> {
            try {
                audit.run();
            } finally {
                tabs.selectToggle(paymentsSelected.get() ? payments : summary);
            }
        });
        tabs.selectToggle(paymentsSelected.get() ? payments : summary);
        getChildren().setAll(label("Order " + value(order, "orderNumber"), "catalog-emphasis"),
                new FlowPane(8, 8, summary, payments, auditTab), area);
    }

    private Node orderDetails(Runnable audit) {
        var header = panel("Order information", content(fields(
                entry("Order identifier", value(order, "id")),
                entry("Dining session", value(detail, "sessionId")),
                entry("Table / pickup", value(order, "serviceReference")),
                entry("Service type", state(text(order, "serviceType"))),
                entry("Submitted", timestamp(order, "submittedAt")),
                entry("Order status", state(text(order, "orderStatus"))),
                entry("Payment status", state(text(order, "paymentStatus"))))));
        var totals = panel("Accepted order totals", totals(object(detail, "totals")));
        return new VBox(14, paired(header, totals),
                panel("Submitted items", content(list(detail, "items", "No submitted items recorded.", this::line))),
                panel("Order status history", content(list(detail, "history", "No status changes recorded.",
                        row -> {
                            String actor = text(row, "actor");
                            return entry(timestamp(row, "timestamp"), state(text(row, "status"))
                                    + " | " + (actor.isBlank() ? "Not recorded" : actor));
                        }), button("View preparation and service history", audit))));
    }

    private Node line(JsonObject item) {
        var elements = new ArrayList<Node>();
        var decline = object(item, "allergyDecline");
        elements.add(label(value(item, "quantity") + " × " + value(item, "name"), "catalog-emphasis"));
        elements.add(fields(entry("Confirmed unit price", amount(item, "baseUnitMinor", currency)),
                entry(decline == null ? "Confirmed line total" : "Original line amount", amount(item, "extendedMinor", currency)),
                entry("Preparation", state(text(item, "preparationStatus")))));
        var packaging = item.get("packagedQuantity");
        if ("DINE_IN".equals(text(order, "serviceType")) && packaging != null
                && rows(detail, "items").stream().anyMatch(line -> line.has("packagedQuantity")
                        && line.get("packagedQuantity").getAsInt() > 0)) {
            elements.add(com.roseroots.kitchen.components.PackagingLabel.label(
                    com.roseroots.kitchen.components.PackagingLabel.split(item.get("quantity").getAsInt(), packaging.getAsInt())));
        }
        if (decline != null) {
            String chef = text(decline, "chef");
            elements.add(label("Declined — Allergy Safety · Excluded from payable amount", "catalog-emphasis"));
            elements.add(fields(entry("Chef", chef.isBlank() ? "Staff identity unavailable" : chef),
                    entry("Decision time", timestamp(decline, "reviewedAt")),
                    entry("Private reason", value(decline, "reason")),
                    entry("Order version", value(decline, "orderVersion")),
                    entry("Item version", value(decline, "itemVersion"))));
        }
        if (!text(item, "instructions").isBlank()) {
            elements.add(entry("Customer instructions", text(item, "instructions")));
        }
        var options = rows(item, "selections");
        if (!options.isEmpty()) {
            var group = new VBox(5, label("Selected options and extras", "field-label"));
            options.forEach(option -> group.getChildren().add(entry(value(option, "name"),
                    amount(option, "adjustmentMinor", currency) + " per item")));
            elements.add(group);
        }
        var section = new VBox(6);
        section.getStyleClass().add("operations-record");
        section.getChildren().addAll(elements);
        return section;
    }

    private Node paymentDetails() {
        var oversight = content(entry("Order payment status", state(text(order, "paymentStatus"))));
        var recoverable = rows(detail, "payments").stream()
                .filter(transaction -> "SUCCESSFUL".equals(text(transaction, "status")))
                .filter(transaction -> "CASH".equals(text(transaction, "method")))
                .filter(transaction -> {
                    var receipt = object(transaction, "receipt");
                    return receipt != null && !text(receipt, "number").isBlank()
                            && !text(transaction, "sessionId").isBlank();
                }).toList();
        if (!recoverable.isEmpty()) {
            var actions = new VBox(8, label("Verified cash receipts", "field-label"));
            for (var transaction : recoverable) {
                var receipt = object(transaction, "receipt");
                String receiptNumber = text(receipt, "number");
                String sessionId = text(transaction, "sessionId");
                var action = button("Authorize receipt recovery", () -> recover.accept(receiptNumber, sessionId));
                if (recoverable.size() > 1) {
                    actions.getChildren().add(entry("Receipt " + receiptNumber,
                            amount(receipt, "amountMinor", currency) + " | " + timestamp(receipt, "issuedAt")));
                }
                actions.getChildren().add(action);
            }
            oversight.getChildren().add(actions);
        }
        var paymentSummary = panel("Payment oversight", oversight);
        var linkedBill = object(detail, "sessionBill");
        var billContent = content(label("Combined session bill unavailable.", "muted"));
        if (linkedBill != null) {
            billContent.getChildren().setAll(entry("Dining session", value(linkedBill, "sessionId")),
                    totals(object(linkedBill, "totals")),
                    entry("Outstanding balance", amount(linkedBill, "outstandingMinor", currency)));
        }
        return new VBox(14, paired(paymentSummary, panel("Combined session bill", billContent)),
                panel("Payments & receipts", content(list(detail, "payments", "No payment transactions recorded.",
                        this::payment, new FlowPane(12, 12)))));
    }

    private Node payment(JsonObject transaction) {
        boolean refund = "REFUND".equals(text(transaction, "kind"));
        var facts = new VBox(8, label(refund ? "Cash refund" : "MPESA".equals(text(transaction, "method")) ? "M-Pesa (sandbox)"
                        : state(text(transaction, "method")), "catalog-emphasis"),
                fields(entry("State", state(text(transaction, "status"))),
                entry("Transaction type", state(text(transaction, "kind"))),
                entry("Amount", amount(transaction, "amountMinor", currency)),
                entry(refund ? "Cash payout ID" : "Internal payment ID", value(transaction, "id")),
                entry("Table / pickup", value(order, "serviceReference")),
                entry("Timestamp", timestamp(transaction, "timestamp")),
                entry("Associated order", value(transaction, "orderId")),
                entry("Associated session", value(transaction, "sessionId"))));
        if ("MPESA".equals(text(transaction, "method"))) {
            facts.getChildren().add(entry("Verified M-Pesa reference", value(transaction, "reference")));
            if (transaction.has("chargedMinor") && !transaction.get("chargedMinor").isJsonNull()) {
                long adjustment = transaction.get("chargedMinor").getAsLong() - transaction.get("amountMinor").getAsLong();
                var rounding = new JsonObject();
                rounding.addProperty("minor", adjustment);
                facts.getChildren().add(fields(entry("Rounding adjustment", amount(rounding, "minor", currency)),
                        entry("M-Pesa amount charged", amount(transaction, "chargedMinor", currency))));
            }
        }
        var cash = object(transaction, "cash");
        if (refund && cash != null) {
            facts.getChildren().add(fields(entry("Original payment ID", value(transaction, "reference")),
                    entry("Paid out by", value(cash, "collector")), entry("Staff role", value(cash, "role")),
                    entry("Payout reason", value(transaction, "refundReason"))));
        } else if (cash != null) {
            facts.getChildren().add(fields(entry("Collected by", value(cash, "collector")),
                    entry("Collector role", value(cash, "role")), entry("Collected at", timestamp(cash, "collectedAt")),
                    entry("Cash received", amount(cash, "receivedMinor", currency)),
                    entry("Change returned", amount(cash, "changeMinor", currency)),
                    entry("Original verifier", value(cash, "verifier")), entry("Original verification", timestamp(cash, "verifiedAt")),
                    entry("Reviewed by", value(cash, "reviewer")), entry("Reviewed at", timestamp(cash, "reviewedAt"))));
        }
        var receipt = object(transaction, "receipt");
        if (receipt == null) {
            if (!refund) facts.getChildren().add(label("No issued receipt supplied.", "muted"));
        } else {
            facts.getChildren().add(fields(entry("Receipt number", value(receipt, "number")),
                    entry("Receipt issued", timestamp(receipt, "issuedAt")),
                    entry("Receipt amount", amount(receipt, "amountMinor", currency))));
        }
        facts.getStyleClass().add("operations-record");
        facts.setPrefWidth(315);
        return facts;
    }

    private VBox totals(JsonObject amounts) {
        return content(fields(entry("Subtotal", amount(amounts, "subtotalMinor", currency)),
                entry("Service charges", amount(amounts, "serviceMinor", currency)),
                entry("Taxes", amount(amounts, "taxMinor", currency)),
                entry("Total", amount(amounts, "totalMinor", currency))));
    }

    private static Node list(JsonObject value, String field, String empty,
                             java.util.function.Function<JsonObject, Node> render) {
        return list(value, field, empty, render, new VBox(8));
    }

    private static Node list(JsonObject value, String field, String empty,
                             java.util.function.Function<JsonObject, Node> render, Pane result) {
        if (!(value.get(field) instanceof JsonArray data)) {
            return label(UNAVAILABLE, "muted");
        }
        if (data.isEmpty()) {
            return label(empty, "muted");
        }
        rows(value, field).forEach(record -> result.getChildren().add(render.apply(record)));
        return result;
    }

    private static VBox entry(String title, String value) {
        Label key = label(title, "field-label");
        Label display = label(value, "muted");
        return new VBox(2, key, display);
    }

    private static FlowPane fields(Node... fields) {
        return new FlowPane(18, 10, fields);
    }

    private static ToggleButton tab(String title, ToggleGroup group, Runnable onSelect) {
        var button = new ToggleButton(title);
        button.setToggleGroup(group);
        button.getStyleClass().add("operations-tab");
        button.setOnAction(event -> {
            button.setSelected(true);
            onSelect.run();
        });
        return button;
    }
}
