package com.roseroots.admin;

import com.roseroots.kitchen.components.StaffDialogs;

import com.google.gson.JsonObject;
import com.google.gson.JsonArray;
import java.math.BigDecimal;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Label;
import javafx.scene.control.TextInputDialog;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.VBox;

final class CashPaymentsWorkspace extends VBox {
    private final AdminApi api;
    private final Runnable expired;
    private final Button refresh = new Button("Refresh cash requests");
    private final Label status = new Label();
    private final VBox requests = new VBox(8);
    private final VBox refunds = new VBox(6);
    private JsonArray displayedRefunds;
    private final ManagerRefresh<JsonArray> updates;
    private JsonArray displayed;
    private boolean working;

    CashPaymentsWorkspace(AdminApi api, Runnable expired) {
        super(10);
        this.api = api;
        this.expired = expired;
        updates = new ManagerRefresh<>(this, expired, this::poll);
        status.setWrapText(true);
        refresh.setOnAction(event -> load());
        getChildren().addAll(refresh, status, refunds, requests);
        load();
    }

    private void load() {
        run(api::cashRequests, data -> { show(data); refreshRefunds(); });
    }

    private void poll() {
        if (!working) updates.read(api::cashRequests, data -> {
            if (!ManagerRefresh.modalOpen(this) && !ManagerRefresh.hasFocus(refunds)) refreshRefunds();
            if (ManagerRefresh.modalOpen(this) || ManagerRefresh.hasFocus(requests)) {
                if (!data.equals(displayed)) status.setText("Cash requests changed. Refresh to review the latest requests.");
            } else show(data);
        }, status::setText);
    }

    private void show(JsonArray data) {
        if (!data.equals(displayed)) {
            displayed = data;
            requests.getChildren().setAll(data.asList().stream().map(entry -> row(entry.getAsJsonObject())).toList());
        }
        status.setText(data.isEmpty() ? "No cash payments to display." : "Connected to shared services.");
    }

    private void refreshRefunds() {
        AdminWorkspace.background(() -> api.adminRows("takeaway-refunds"), (data, failure) -> {
            if (getScene() == null || failure != null || data.equals(displayedRefunds)) return;
            displayedRefunds = data;
            refunds.getChildren().setAll(data.asList().stream().map(entry -> refund(entry.getAsJsonObject())).toList());
        });
    }

    private VBox refund(JsonObject row) {
        boolean mpesa = row.has("originalMethod") && "MPESA".equals(row.get("originalMethod").getAsString());
        String summary = (mpesa ? "M-Pesa cash payout | " : "Takeaway refund | ") + row.get("pickupReference").getAsString() + " | "
                + row.get("dish").getAsString() + " | "
                + com.roseroots.kitchen.components.CashCollectionDialog.money(row.get("amountMinor").getAsLong());
        var label = new Label(summary);
        label.setWrapText(true);
        if (!row.get("returnedAt").isJsonNull()) {
            var returned = new Label("Returned by " + row.get("returnedBy").getAsString() + " ("
                    + row.get("returnedRole").getAsString() + ") | " + localTime(row.get("returnedAt").getAsString()));
            returned.setWrapText(true);
            if (row.has("reason") && !row.get("reason").isJsonNull()) {
                var reason = new Label(row.get("reason").getAsString());
                reason.setWrapText(true);
                return new VBox(4, label, returned, reason);
            }
            return new VBox(4, label, returned);
        }
        var button = new Button(mpesa ? "Refund in Cash" : "Confirm cash returned");
        button.setOnAction(event -> com.roseroots.kitchen.components.CashRefundDialog.confirm(getScene().getWindow(),
                summary, mpesa).ifPresent(confirmation ->
                run(() -> api.adminWrite("takeaway-refunds/" + java.util.UUID.fromString(row.get("itemId").getAsString()),
                        "POST", confirmation, 200), saved -> refreshRefunds())));
        return new VBox(4, label, button);
    }

    private VBox row(JsonObject request) {
        String amount = "KSh " + BigDecimal.valueOf(request.get("amountMinor").getAsLong(), 2).toPlainString();
        boolean cancellation = request.get("cancellationRequested").getAsBoolean();
        boolean collected = request.has("collection");
        boolean settled = "SUCCEEDED".equals(request.get("status").getAsString());
        boolean reviewed = request.has("review");
        var confirm = new Button(settled ? "Acknowledge review"
                : request.has("takeawayCheckout") ? "Retry paid Takeaway order" : "Settle previously recorded cash");
        confirm.setDisable(!collected || reviewed);
        confirm.setVisible(collected);
        confirm.setManaged(collected);
        confirm.setOnAction(event -> confirm(request, amount, settled));
        var collect = new Button("Record cash");
        collect.setDisable(collected || cancellation || settled);
        collect.setVisible(!settled);
        collect.setManaged(!settled);
        collect.setOnAction(event -> com.roseroots.kitchen.components.CashCollectionDialog.show(getScene().getWindow(),
                location(request) + " | " + orderNumbers(request), request.get("amountMinor").getAsLong())
                .ifPresent(received -> {
                    var body = version(request);
                    body.addProperty("receivedMinor", received);
                    run(() -> api.collectCash(request.get("id").getAsString(), body), saved -> load());
                }));
        var failed = new Button(cancellation ? "Resolve cancellation" : "Record failed collection");
        failed.setDisable(collected);
        failed.setVisible(!settled);
        failed.setManaged(!settled);
        failed.setOnAction(event -> resolve(request, cancellation));
        var info = new Label(cancellation ? "Cancellation requested. Verify whether cash was collected." : "Awaiting cash collection");
        var heading = new Label(location(request) + " · " + amount);
        var orders = new Label(orderNumbers(request));
        orders.setWrapText(true);
        if (collected) {
            var record = request.getAsJsonObject("collection");
            info.setText((settled ? "Succeeded" : "Pending") + " | Collected by " + record.get("collector").getAsString()
                    + " (" + record.get("role").getAsString() + ")\n" + collectionDetails(record));
        }
        if (reviewed) {
            var review = request.getAsJsonObject("review");
            info.setText(info.getText() + "\nReviewed by " + review.get("manager").getAsString()
                    + " | " + localTime(review.get("reviewedAt").getAsString()));
        }
        info.setWrapText(true);
        return new VBox(5, heading, orders, info, new FlowPane(8, 5, collect, confirm, failed));
    }

    private static String location(JsonObject request) {
        var service = request.getAsJsonObject("service");
        if (service == null) return "Visit " + request.get("sessionId").getAsString();
        return service.get("mode").getAsString().equals("DINE_IN")
                ? "DINE-IN · Table " + service.get("tableNumber").getAsString()
                : "TAKEAWAY · Pickup " + service.get("pickupReference").getAsString();
    }

    private static String orderNumbers(JsonObject request) {
        var orders = request.getAsJsonArray("orders");
        if (orders == null || orders.isEmpty()) return request.has("takeawayCheckout") ? "Takeaway checkout" : "Order numbers unavailable";
        return "Orders " + java.util.stream.StreamSupport.stream(orders.spliterator(), false)
                .map(row -> row.getAsJsonObject().get("orderNumber").getAsString())
                .collect(java.util.stream.Collectors.joining(", "));
    }

    private static String collectionDetails(JsonObject record) {
        return "Received " + com.roseroots.kitchen.components.CashCollectionDialog.money(record.get("receivedMinor").getAsLong())
                + " | Change " + com.roseroots.kitchen.components.CashCollectionDialog.money(record.get("changeMinor").getAsLong())
                + "\n" + localTime(record.get("collectedAt").getAsString());
    }

    private static String localTime(String instant) {
        return java.time.OffsetDateTime.parse(instant)
                .atZoneSameInstant(java.time.ZoneId.systemDefault())
                .format(java.time.format.DateTimeFormatter.ofPattern("MMM d, yyyy h:mm:ss a z"));
    }

    private void confirm(JsonObject request, String amount, boolean settled) {
        String action = settled ? "Acknowledge review"
                : request.has("takeawayCheckout") ? "Retry paid Takeaway order" : "Settle previously recorded cash";
        var prompt = new Alert(Alert.AlertType.CONFIRMATION, "", ButtonType.CANCEL, ButtonType.OK);
        var summary = new Label(location(request) + "\n" + orderNumbers(request) + "\n"
                + "Amount due " + amount + "\n" + collectionDetails(request.getAsJsonObject("collection"))
                + (settled ? "\nThis records your review. The payment and receipt stay as issued."
                        : "\nConfirm that the recorded cash was actually received. This settles the payment and issues its receipt."));
        summary.setWrapText(true);
        prompt.getDialogPane().setContent(summary);
        ((Button) prompt.getDialogPane().lookupButton(ButtonType.OK)).setText(action);
        prompt.initOwner(getScene().getWindow());
        prompt.setHeaderText(action);
        StaffDialogs.theme(prompt);
        StaffDialogs.destructive(prompt, ButtonType.OK);
        prompt.setTitle(action);
        prompt.showAndWait().filter(button -> button == ButtonType.OK).ifPresent(button -> {
            var body = version(request);
            String id = request.get("id").getAsString();
            if (settled) {
                body.addProperty("expectedBillVersion", request.get("billVersion").getAsLong());
                run(() -> api.reviewCash(id, body), saved -> load());
            } else {
                body.addProperty("receivedMinor", request.getAsJsonObject("collection").get("receivedMinor").getAsLong());
                run(() -> api.collectCash(id, body), saved -> load());
            }
        });
    }

    private void resolve(JsonObject request, boolean cancellation) {
        var prompt = new TextInputDialog();
        prompt.initOwner(getScene().getWindow());
        String action = cancellation ? "Resolve cancellation" : "Record failed collection";
        prompt.setTitle(action);
        prompt.setHeaderText("Verify no cash was collected and record a reason");
        prompt.setContentText("Reason");
        var submit = (Button) prompt.getDialogPane().lookupButton(ButtonType.OK);
        submit.setText(action);
        submit.disableProperty().bind(javafx.beans.binding.Bindings.createBooleanBinding(() -> {
            String reason = prompt.getEditor().getText().strip();
            return reason.isEmpty() || reason.length() > 240;
        }, prompt.getEditor().textProperty()));
        StaffDialogs.theme(prompt);
        StaffDialogs.destructive(prompt, ButtonType.OK);
        prompt.showAndWait().map(String::strip).ifPresent(reason -> {
            if (reason.isEmpty() || reason.length() > 240) {
                status.setText("Enter a reason of 1–240 characters.");
                return;
            }
            var body = version(request);
            body.addProperty("status", cancellation ? "CANCELLED" : "FAILED");
            body.addProperty("reason", reason);
            run(() -> api.resolveCash(request.get("id").getAsString(), body), saved -> load());
        });
    }

    private static JsonObject version(JsonObject entry) {
        var body = new JsonObject();
        body.addProperty("expectedVersion", entry.get("version").getAsLong());
        return body;
    }

    private <T> void run(Callable<T> task, Consumer<T> done) {
        updates.cancel();
        working = true;
        refresh.setDisable(true);
        requests.setDisable(true);
        status.setText("Contacting payment service…");
        AdminWorkspace.background(task, (result, error) -> {
            working = false;
            refresh.setDisable(false);
            requests.setDisable(false);
            if (error == null) {
                status.setText("");
                done.accept(result);
            } else if (error instanceof AdminApi.Rejected rejected && (rejected.status == 401 || rejected.status == 403)) {
                expired.run();
            } else {
                status.setText("The payment action could not be confirmed. Refresh before retrying.");
            }
        });
    }
}
