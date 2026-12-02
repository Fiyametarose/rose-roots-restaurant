package com.roseroots.server.ordering;

import jakarta.servlet.http.HttpServletRequest;
import java.security.Principal;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import static com.roseroots.server.ordering.OrderingController.body;
import static com.roseroots.server.ordering.OrderingController.response;
import static com.roseroots.server.ordering.OrderingJson.*;
import static com.roseroots.server.ordering.OrderingSecurity.Actor;

@RestController
@RequestMapping("/api/v1")
@Profile("catalog")
class PaymentController {
    private static final String JSON = MediaType.APPLICATION_JSON_VALUE;
    private final Payments payments;

    private final ReceiptRecovery recovery;
    private final TakeawayCheckout takeaway;

    private final DarajaPayments daraja;

    PaymentController(Payments payments, ReceiptRecovery recovery, TakeawayCheckout takeaway, DarajaPayments daraja) {
        this.daraja = daraja;
        this.payments = payments;
        this.recovery = recovery;
        this.takeaway = takeaway;
    }

    @PostMapping(path = "/admin/receipts/{receipt}/recovery", consumes = JSON)
    ResponseEntity<String> issue(@PathVariable("receipt") String receipt, Principal manager, HttpServletRequest request) {
        requireSecure(request);
        var input = fields(body(request), "sessionId", "terminalId");
        return response(201, recovery.issue(id(receipt), id(text(input, "sessionId", 36)),
                id(text(input, "terminalId", 36)), manager.getName()));
    }

    @PostMapping("/admin/receipt-recovery/{grant}/revoke")
    ResponseEntity<String> revoke(@PathVariable("grant") String grant, Principal manager, HttpServletRequest request) {
        requireSecure(request);
        recovery.revoke(id(grant), manager.getName());
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @PostMapping(path = "/receipt-recovery/redeem", consumes = JSON)
    ResponseEntity<String> redeem(@AuthenticationPrincipal Actor actor, HttpServletRequest request) {
        requireSecure(request);
        var input = fields(body(request), "code", "redemptionKey");
        return response(200, recovery.redeem(actor, text(input, "code", 64), id(text(input, "redemptionKey", 36)), false));
    }

    @PostMapping(path = "/receipt-recovery/complete", consumes = JSON)
    ResponseEntity<String> complete(@AuthenticationPrincipal Actor actor, HttpServletRequest request) {
        requireSecure(request);
        var input = fields(body(request), "code", "redemptionKey");
        recovery.redeem(actor, text(input, "code", 64), id(text(input, "redemptionKey", 36)), true);
        return response(200, object().put("completed", true));
    }

    private static void requireSecure(HttpServletRequest request) {
        if (!request.isSecure()) throw new OrderingProblem(403, "FORBIDDEN", "Receipt recovery requires HTTPS.");
    }

    @PostMapping(path = "/sessions/{id}/takeaway-checkout", consumes = JSON)
    ResponseEntity<String> stageTakeaway(@AuthenticationPrincipal Actor actor, @PathVariable("id") String session,
                                         HttpServletRequest request) {
        requireSecure(request);
        var raw = body(request);
        if (!(raw instanceof com.fasterxml.jackson.databind.node.ObjectNode input)) throw OrderingProblem.bad("Expected a checkout object.");
        String method = input.has("method") ? choice(input, "method", "CASH", "MPESA") : "CASH";
        String phone = "MPESA".equals(method) ? text(input, "phoneNumber", 12) : null;
        input.remove("method");
        if (phone != null) input.remove("phoneNumber");
        fields(input, "sessionId", "quoteId", "visitAllergy", "lines", "allergyReviewed");
        var staged = takeaway.stage(actor, id(session), input, bearer(request), method, phone);
        if ("MPESA".equals(method)) daraja.dispatch(id(staged.path("paymentId").asText()));
        return response(200, staged);
    }

    @GetMapping("/sessions/{id}/takeaway-checkout")
    ResponseEntity<String> readTakeaway(@AuthenticationPrincipal Actor actor, @PathVariable("id") String session,
                                        HttpServletRequest request) {
        requireSecure(request);
        return response(200, takeaway.read(actor, id(session), bearer(request)));
    }

    @PostMapping("/sessions/{id}/takeaway-checkout/release")
    ResponseEntity<String> releaseTakeaway(@AuthenticationPrincipal Actor actor, @PathVariable("id") String session,
                                           HttpServletRequest request) {
        requireSecure(request);
        takeaway.release(actor, id(session));
        return response(200, object().put("released", true));
    }

    private static String bearer(HttpServletRequest request) {
        var header = request.getHeader("Authorization");
        if (header == null || header.length() <= 7) throw OrderingProblem.missing();
        return header.substring(7).strip();
    }

    @GetMapping("/kitchen/takeaway-refunds")
    ResponseEntity<String> refunds(@AuthenticationPrincipal Actor actor) {
        return response(200, takeaway.refunds(actor));
    }

    @PostMapping("/kitchen/takeaway-refunds/{item}")
    ResponseEntity<String> returnCash(@AuthenticationPrincipal Actor actor, @PathVariable("item") String item, HttpServletRequest request) {
        return confirmCashRefund(actor, null, item, request);
    }

    @GetMapping("/admin/takeaway-refunds")
    ResponseEntity<String> managerRefunds() {
        return response(200, takeaway.refunds(null));
    }

    @PostMapping("/admin/takeaway-refunds/{item}")
    ResponseEntity<String> managerReturnCash(Principal manager, @PathVariable("item") String item,
                                             HttpServletRequest request) {
        return confirmCashRefund(null, manager.getName(), item, request);
    }

    private ResponseEntity<String> confirmCashRefund(Actor actor, String manager, String item, HttpServletRequest request) {
        String reason = null;
        boolean confirmed = false;
        if (request.getContentLengthLong() != 0) {
            var input = body(request);
            if (input != null && !(input.isObject() && input.isEmpty())) {
                fields(input, "reason", "cashHandedOver");
                reason = text(input, "reason", 240).strip();
                if (reason.isBlank() || !input.path("cashHandedOver").isBoolean()) {
                    throw OrderingProblem.bad("A payout reason and cash confirmation are required.");
                }
                confirmed = input.path("cashHandedOver").booleanValue();
            }
        }
        return response(200, takeaway.returnCash(actor, manager, id(item), reason, confirmed));
    }

    @GetMapping("/sessions/{id}/payable-balance")
    ResponseEntity<String> balance(@AuthenticationPrincipal Actor actor, @PathVariable("id") String session) {
        return response(200, payments.balance(actor, id(session)));
    }

    @PostMapping(path = "/sessions/{id}/payments", consumes = JSON)
    ResponseEntity<String> start(@AuthenticationPrincipal Actor actor, @PathVariable("id") String session,
                                 @RequestHeader("Idempotency-Key") String key, HttpServletRequest request) {
        var input = body(request);
        if (input == null || !input.isObject()) throw OrderingProblem.bad("Expected a payment object.");
        String method = choice(input, "method", "CASH", "MPESA", "CARD");
        String phone = null;
        if ("MPESA".equals(method)) {
            requireSecure(request);
            if (input.has("phoneNumber")) phone = text(fields(input, "method", "expectedBillVersion", "phoneNumber"), "phoneNumber", 12);
            else fields(input, "method", "expectedBillVersion");
        } else fields(input, "method", "expectedBillVersion");
        var result = payments.start(actor, id(session), id(key), method,
                integer(input, "expectedBillVersion", 1, MAX_SAFE), phone);
        if ("MPESA".equals(method)) daraja.dispatch(id(result.body().path("id").asText()));
        return response(result);
    }

    @GetMapping("/sessions/{id}/payments/{paymentId}")
    ResponseEntity<String> read(@AuthenticationPrincipal Actor actor, @PathVariable("id") String session,
                                @PathVariable("paymentId") String payment) {
        return response(200, payments.read(actor, id(session), id(payment)));
    }

    @PostMapping(path = "/sessions/{id}/payments/{paymentId}/cancel", consumes = JSON)
    ResponseEntity<String> cancel(@AuthenticationPrincipal Actor actor, @PathVariable("id") String session,
                                  @PathVariable("paymentId") String payment, HttpServletRequest request) {
        var input = fields(body(request), "expectedVersion");
        return response(200, payments.cancel(actor, id(session), id(payment), integer(input, "expectedVersion", 1, MAX_SAFE)));
    }

    @PostMapping("/sessions/{id}/payments/{paymentId}/reconcile")
    ResponseEntity<String> reconcile(@AuthenticationPrincipal Actor actor, @PathVariable("id") String session,
                                     @PathVariable("paymentId") String payment, HttpServletRequest request) {
        requireSecure(request);
        var current = payments.read(actor, id(session), id(payment));
        if ("MPESA".equals(current.path("method").asText()) && "PENDING".equals(current.path("status").asText())) {
            daraja.dispatch(id(payment));
            daraja.reconcile(id(payment));
        }
        return response(200, payments.read(actor, id(session), id(payment)));
    }

    @PostMapping(path = "/payments/daraja/callback/{paymentId}", consumes = JSON)
    ResponseEntity<String> darajaCallback(@PathVariable("paymentId") String payment, HttpServletRequest request) {
        requireSecure(request);
        var input = body(request);
        if (input == null || !input.isObject()) throw OrderingProblem.bad("Expected a callback object.");
        daraja.callback(id(payment), input);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @GetMapping("/sessions/{id}/receipts/{receiptId}")
    ResponseEntity<String> receipt(@AuthenticationPrincipal Actor actor, @PathVariable("id") String session,
                                   @PathVariable("receiptId") String receipt) {
        return response(200, payments.receipt(actor, id(session), id(receipt)));
    }

    @GetMapping("/admin/payments")
    ResponseEntity<String> staffQueue() { return response(200, payments.staffQueue(null)); }

    @GetMapping("/kitchen/cash-payments")
    ResponseEntity<String> kitchenCash(@AuthenticationPrincipal Actor actor) {
        return response(200, payments.staffQueue(actor));
    }

    @PostMapping(path = "/kitchen/cash-payments/{id}", consumes = JSON)
    ResponseEntity<String> collectStaff(@PathVariable("id") String payment, @AuthenticationPrincipal Actor actor,
                                        HttpServletRequest request) {
        return collect(payment, actor, null, request);
    }

    @PostMapping(path = "/admin/payments/{id}/collect-cash", consumes = JSON)
    ResponseEntity<String> collectManager(@PathVariable("id") String payment, Principal manager, HttpServletRequest request) {
        return collect(payment, null, manager.getName(), request);
    }

    private ResponseEntity<String> collect(String payment, Actor actor, String manager, HttpServletRequest request) {
        var input = fields(body(request), "expectedVersion", "receivedMinor");
        var paymentId = id(payment);
        var captured = payments.collectCash(paymentId, integer(input, "expectedVersion", 1, MAX_SAFE),
                integer(input, "receivedMinor", 1, MAX_SAFE), actor, manager);
        if (!payments.isTakeawayCheckout(paymentId) || "SUCCEEDED".equals(captured.path("status").asText())) {
            return response(200, captured);
        }
        try {
            return response(200, payments.finishTakeawayCapture(paymentId));
        } catch (OrderingProblem | DataAccessException failure) {
            // The preceding capture transaction has committed. Leave it listed for an authorized retry.
            return response(200, captured.put("checkoutRecoveryRequired", true));
        }
    }

    @PostMapping(path = "/admin/payments/{paymentId}/review-cash", consumes = JSON)
    ResponseEntity<String> review(@PathVariable("paymentId") String payment, Principal manager, HttpServletRequest request) {
        var input = fields(body(request), "expectedVersion", "expectedBillVersion");
        return response(200, payments.reviewCash(id(payment), integer(input, "expectedVersion", 1, MAX_SAFE),
                integer(input, "expectedBillVersion", 1, MAX_SAFE), manager.getName()));
    }

    @PostMapping(path = "/admin/payments/{paymentId}/resolve-cash", consumes = JSON)
    ResponseEntity<String> resolve(@PathVariable("paymentId") String payment, Principal manager, HttpServletRequest request) {
        var input = fields(body(request), "expectedVersion", "status", "reason");
        String reason = text(input, "reason", 240).strip();
        if (reason.isEmpty()) throw OrderingProblem.bad("A resolution reason is required.");
        return response(200, payments.resolveCash(id(payment), integer(input, "expectedVersion", 1, MAX_SAFE),
                choice(input, "status", "FAILED", "CANCELLED"), reason, manager.getName()));
    }

    @PostMapping(path = "/sessions/{id}/close", consumes = JSON)
    ResponseEntity<String> closeOwned(@AuthenticationPrincipal Actor actor, @PathVariable("id") String session,
                                      HttpServletRequest request) {
        var input = body(request);
        fields(input, input.has("intent") ? new String[]{"expectedBillVersion", "intent"} : new String[]{"expectedBillVersion"});
        long version = integer(input, "expectedBillVersion", 1, MAX_SAFE);
        if (input.has("intent")) {
            choice(input, "intent", "START_NEW_CUSTOMER");
            return response(200, payments.resetOwned(actor, id(session), version));
        }
        return response(200, payments.closeOwned(actor, id(session), version));
    }

    @PostMapping(path = "/admin/sessions/{id}/close", consumes = JSON)
    ResponseEntity<String> close(@PathVariable("id") String session, Principal manager, HttpServletRequest request) {
        var input = fields(body(request), "expectedBillVersion");
        return response(200, payments.close(id(session), integer(input, "expectedBillVersion", 1, MAX_SAFE), manager.getName()));
    }

    @ExceptionHandler(OrderingProblem.class)
    ResponseEntity<String> problem(OrderingProblem error) {
        return ResponseEntity.status(error.status).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .cacheControl(CacheControl.noStore()).body(error.body().toString());
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<String> storage() {
        return problem(new OrderingProblem(503, "SERVICE_UNAVAILABLE", "Payment storage is unavailable."));
    }
}
