package com.roseroots.customer.services.api;

import com.google.gson.JsonObject;
import com.roseroots.customer.models.Ordering;
import com.roseroots.customer.models.Payment;
import com.roseroots.customer.services.PaymentService;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.stream.Collectors;

public final class RestPaymentClient implements PaymentService {
    private final SpringBootOrderService rest;
    public RestPaymentClient(SpringBootOrderService rest) { this.rest = rest; }

    @Override public CompletionStage<Payment.Balance> balance(UUID session) {
        return rest.get(path(session) + "payable-balance").thenApply(json -> {
            verify(json, session, false);
            long payable = amount(json, "payableMinor", 0);
            long settled = amount(json, "settledMinor", 0);
            long outstanding = amount(json, "outstandingMinor", 0);
            if (payable - settled != outstanding) throw invalid();
            var blocked = json.getAsJsonArray("blockedReasons").asList().stream().map(value -> value.getAsString())
                    .collect(Collectors.toUnmodifiableSet());
            return new Payment.Balance(session, amount(json, "billVersion", 1), payable, settled, outstanding,
                    blocked,
                    optionalId(json, "openAttemptId"), json.has("settledAttemptId") ? optionalId(json, "settledAttemptId") : null,
                    json.getAsJsonArray("availableMethods").asList().stream()
                            .anyMatch(value -> "CASH".equals(value.getAsString())),
                    json.has("readyToFinish") ? json.get("readyToFinish").getAsBoolean()
                            : blocked.contains("SESSION_NOT_OPEN"),
                    json.getAsJsonArray("availableMethods").asList().stream()
                            .anyMatch(value -> "MPESA".equals(value.getAsString())));
        });
    }

    /** The server confirms when settlement and service permit the final review. */
    public static boolean readyForReviewInvitation(Payment.Balance balance) {
        return balance.readyToFinish()
                && balance.outstanding() == 0 && balance.openAttempt() == null
                && balance.settledAttempt() != null;
    }

    public CompletionStage<Boolean> finishVisit(UUID session) {
        return balance(session).thenCompose(bill -> {
            if (bill.outstanding() != 0 || bill.openAttempt() != null || bill.settledAttempt() == null) {
                throw new com.roseroots.customer.services.OrderService.Problem("VISIT_NOT_COMPLETE", false);
            }
            return close(session, bill.billVersion(), false);
        });
    }

    public CompletionStage<Boolean> startNewCustomer(UUID session) {
        return balance(session).thenCompose(bill -> close(session, bill.billVersion(), true));
    }

    private CompletionStage<Boolean> close(UUID session, long version, boolean reset) {
        var body = new JsonObject();
        body.addProperty("expectedBillVersion", version);
        if (reset) body.addProperty("intent", "START_NEW_CUSTOMER");
        return rest.call(path(session) + "close", body, null, result -> {
            if (!session.equals(id(result, "sessionId")) || !"CLOSED".equals(result.get("status").getAsString())) throw invalid();
            return true;
        });
    }

    @Override public CompletionStage<Payment.Attempt> start(UUID session, long version, UUID key) {
        return start(session, version, key, Payment.Method.CASH, null);
    }

    @Override public CompletionStage<Payment.Attempt> start(UUID session, long version, UUID key,
                                                            Payment.Method method, String phone) {
        var body = new JsonObject();
        body.addProperty("expectedBillVersion", version);
        body.addProperty("method", method.name());
        if (method == Payment.Method.MPESA) body.addProperty("phoneNumber", phone);
        return rest.call(path(session) + "payments", body, key, json -> {
            var attempt = readAttempt(json, session, null);
            if (attempt.billVersion() != version || attempt.method() != method) throw invalid();
            return attempt;
        });
    }

    @Override public CompletionStage<Payment.Attempt> attempt(UUID session, UUID id) {
        return rest.get(path(session) + "payments/" + id).thenApply(json -> readAttempt(json, session, id));
    }

    @Override public CompletionStage<Payment.Attempt> reconcile(UUID session, UUID id) {
        return rest.call(path(session) + "payments/" + id + "/reconcile", new JsonObject(), null, json -> {
            var attempt = readAttempt(json, session, id);
            if (attempt.method() != Payment.Method.MPESA) throw invalid();
            return attempt;
        });
    }

    @Override public CompletionStage<Payment.Attempt> cancel(UUID session, UUID id, long version) {
        var body = new JsonObject();
        body.addProperty("expectedVersion", version);
        return rest.call(path(session) + "payments/" + id + "/cancel", body, null,
                json -> readAttempt(json, session, id));
    }

    @Override public CompletionStage<Payment.Receipt> receipt(UUID session, UUID id) {
        return rest.get(path(session) + "receipts/" + id).thenApply(json -> readReceipt(json, session, id));
    }

    public CompletionStage<Payment.Receipt> redeem(String code, UUID key) {
        return rest.call("receipt-recovery/redeem", recoveryInput(code, key), null, json -> {
            var receipt = readReceipt(json.getAsJsonObject("receipt"), id(json, "sessionId"), id(json, "receiptId"));
            if (!receipt.paymentId().equals(id(json, "paymentId")) || receipt.amount() != amount(json, "amountMinor", 1)) {
                throw invalid();
            }
            return receipt;
        });
    }

    public CompletionStage<Boolean> completeRecovery(String code, UUID key) {
        return rest.call("receipt-recovery/complete", recoveryInput(code, key), null,
                json -> json.get("completed").getAsBoolean());
    }

    private static JsonObject recoveryInput(String code, UUID key) {
        var body = new JsonObject();
        body.addProperty("code", code);
        body.addProperty("redemptionKey", key.toString());
        return body;
    }

    private static Payment.Receipt readReceipt(JsonObject json, UUID session, UUID id) {
        verify(json, session, true);
        if (!id.equals(id(json, "id"))) throw invalid();
        var lines = json.getAsJsonArray("lines").asList().stream().map(value -> {
            var line = value.getAsJsonObject();
            return new Payment.Line(id(line, "orderId"), id(line, "itemId"),
                    SpringBootOrderService.price(line.getAsJsonObject("pricing")));
        }).toList();
        var service = json.getAsJsonObject("service");
        String pickup = service != null && "TAKEAWAY".equals(service.get("mode").getAsString())
                ? service.get("pickupReference").getAsString() : null;
        var method = method(json);
        var number = json.get("mpesaReceiptNumber");
        String reference = method == Payment.Method.MPESA && number != null && number.isJsonPrimitive()
                && number.getAsJsonPrimitive().isString() && number.getAsString().matches("[A-Z0-9]{8,32}")
                ? number.getAsString() : null;
        long bill = amount(json, "amountMinor", 0);
        long charged = method == Payment.Method.MPESA && json.has("chargedMinor") ? amount(json, "chargedMinor", 0) : bill;
        if (charged != (method == Payment.Method.MPESA ? Payment.mpesaCharge(bill) : bill)
                || json.has("roundingAdjustmentMinor") && amount(json, "roundingAdjustmentMinor", 0) != charged - bill) {
            throw invalid();
        }
        return new Payment.Receipt(id, session, id(json, "paymentId"), bill,
                Instant.parse(json.get("verifiedAt").getAsString()), lines, pickup, method, reference, charged);
    }

    private static Payment.Attempt readAttempt(JsonObject json, UUID session, UUID expected) {
        verify(json, session, true);
        var id = id(json, "id");
        var status = Payment.Status.valueOf(json.get("status").getAsString());
        var receipt = optionalId(json, "receiptId");
        if ((expected != null && !expected.equals(id)) || (status == Payment.Status.SUCCEEDED) != (receipt != null)) {
            throw invalid();
        }
        return new Payment.Attempt(id, session, status, amount(json, "billVersion", 1),
                amount(json, "version", 1), amount(json, "amountMinor", 0),
                json.get("cancellationRequested").getAsBoolean(), receipt,
                json.has("cashCollected") && json.get("cashCollected").getAsBoolean(), method(json));
    }

    private static void verify(JsonObject json, UUID session, boolean hasMethod) {
        if (!session.equals(id(json, "sessionId")) || !"KES".equals(json.get("currency").getAsString())
                ) throw invalid();
        if (hasMethod) method(json);
    }

    private static Payment.Method method(JsonObject json) {
        if (!json.has("method") || json.get("method").isJsonNull()) throw invalid();
        return switch (json.get("method").getAsString()) {
            case "CASH" -> Payment.Method.CASH;
            case "MPESA" -> Payment.Method.MPESA;
            default -> throw invalid();
        };
    }

    private static String path(UUID session) { return "sessions/" + session + "/"; }
    private static UUID id(JsonObject values, String key) { return Ordering.canonicalId(values.get(key).getAsString()); }
    private static UUID optionalId(JsonObject values, String key) {
        return values.get(key).isJsonNull() ? null : id(values, key);
    }

    private static long amount(JsonObject values, String key, long minimum) {
        var value = values.getAsJsonPrimitive(key);
        if (!value.isNumber()) throw invalid();
        long number = value.getAsBigDecimal().longValueExact();
        if (number < minimum || number > 9_007_199_254_740_991L) throw invalid();
        return number;
    }

    private static com.roseroots.customer.services.OrderService.Problem invalid() {
        return new com.roseroots.customer.services.OrderService.Problem("INVALID_RESPONSE", false);
    }
}
