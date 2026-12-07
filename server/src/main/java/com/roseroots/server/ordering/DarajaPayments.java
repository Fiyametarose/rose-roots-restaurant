package com.roseroots.server.ordering;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
@Profile("catalog")
class DarajaPayments {
    private final JdbcClient jdbc;
    private final DarajaGateway gateway;
    private final Payments payments;

    DarajaPayments(JdbcClient jdbc, DarajaGateway gateway, Payments payments) {
        this.jdbc = jdbc;
        this.gateway = gateway;
        this.payments = payments;
    }

    void dispatch(UUID payment) {
        if (!gateway.enabled() || !jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM daraja_stk_payment WHERE payment_id=:id AND dispatch_at IS NULL)
                """).param("id", payment).query(Boolean.class).single()) return;
        try {
            String token = gateway.accessToken();
            // The send claim survives crashes. An ambiguous send must never prompt a second debit.
            var pending = jdbc.sql("""
                    UPDATE daraja_stk_payment d SET dispatch_at=now() FROM payment_attempt p
                    WHERE d.payment_id=:id AND p.id=d.payment_id AND p.status='PENDING' AND d.dispatch_at IS NULL
                    RETURNING d.phone,p.amount_minor
                    """).param("id", payment).query((rs, n) -> new StkCharge(rs.getString(1), rs.getLong(2))).optional();
            if (pending.isEmpty()) return;
            var response = gateway.initiate(token, payment, pending.get().phone(), DarajaGateway.chargedMinor(pending.get().amount()));
            String checkout = providerId(response, "CheckoutRequestID");
            String merchant = providerId(response, "MerchantRequestID");
            if ("0".equals(response.path("ResponseCode").asText()) && checkout != null && merchant != null) {
                jdbc.sql("""
                        UPDATE daraja_stk_payment SET checkout_request_id=:checkout,merchant_request_id=:merchant
                        WHERE payment_id=:id
                        """).param("checkout", checkout).param("merchant", merchant).param("id", payment).update();
            } else if (checkout == null && merchant == null
                    && response.path("ResponseCode").asText().matches("[1-9][0-9]*")) {
                payments.failDaraja(payment, "FAILED");
            }
        } catch (IOException | OrderingProblem unavailable) {
            // Retain the attempt; a transport failure does not establish whether it was charged.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    void callback(UUID payment, JsonNode body) {
        var callback = body.path("Body").path("stkCallback");
        String checkout = providerId(callback, "CheckoutRequestID");
        String merchant = providerId(callback, "MerchantRequestID");
        if (checkout == null || merchant == null) return;
        if (jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM daraja_stk_payment WHERE payment_id=:id
                    AND checkout_request_id=:checkout AND merchant_request_id=:merchant)
                """).param("id", payment).param("checkout", checkout).param("merchant", merchant)
                .query(Boolean.class).single()) reconcile(payment);
    }

    void reconcile(UUID payment) {
        if (!gateway.enabled()) return;
        if (payments.hasDarajaConfirmation(payment)) {
            complete(payment);
            return;
        }
        var request = jdbc.sql("""
                UPDATE daraja_stk_payment d SET last_query_at=now() FROM payment_attempt p
                WHERE d.payment_id=:id AND p.id=d.payment_id AND p.status='PENDING'
                    AND d.checkout_request_id IS NOT NULL
                    AND (d.last_query_at IS NULL OR d.last_query_at<now()-interval '30 seconds')
                RETURNING d.checkout_request_id,d.merchant_request_id
                """).param("id", payment).query((rs,n) -> new RequestIds(rs.getString(1),rs.getString(2))).optional();
        if (request.isEmpty()) return;
        try {
            var ids = request.get();
            var result = gateway.query(ids.checkout());
            if (!ids.checkout().equals(providerId(result, "CheckoutRequestID"))
                    || !ids.merchant().equals(providerId(result, "MerchantRequestID"))) return;
            switch (result.path("ResultCode").asText()) {
                case "0" -> {
                    // Callback fields are untrusted. Use a receipt number only from the authenticated query.
                    var number = result.path("MpesaReceiptNumber");
                    String reference = number.isTextual() && number.asText().matches("[A-Z0-9]{8,32}")
                            ? number.asText() : null;
                    payments.confirmDaraja(payment, reference);
                    complete(payment);
                }
                case "1032" -> payments.failDaraja(payment, "CANCELLED");
                case "1", "17", "26", "1037", "2001" -> payments.failDaraja(payment, "FAILED");
                default -> { /* Unknown or still processing. Keep the payment pending. */ }
            }
        } catch (IOException | OrderingProblem unavailable) {
            // The next callback or authorized reconciliation can retry the status query.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void complete(UUID payment) {
        try {
            payments.finishDaraja(payment);
        } catch (OrderingProblem blocked) {
            // Persisted provider confirmation remains available for a later admission retry.
        }
    }

    static String providerId(JsonNode value, String field) {
        String id = value.path(field).asText("");
        return id.matches("[A-Za-z0-9_-]{1,160}") ? id : null;
    }

    private record StkCharge(String phone, long amount) {}
    private record RequestIds(String checkout, String merchant) {}
}
