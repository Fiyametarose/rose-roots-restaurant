package com.roseroots.customer.components;

import com.google.gson.JsonObject;
import com.roseroots.customer.models.Payment;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TakeawayReceiptTest {
    @Test
    void receiptExportRequiresConfirmedMatchingCheckout() {
        var receipt = new Payment.Receipt(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                49000, Instant.EPOCH, List.of(), "T014");
        var checkout = new JsonObject();
        checkout.addProperty("status", "PENDING");
        checkout.addProperty("sessionId", receipt.sessionId().toString());
        checkout.addProperty("receiptId", receipt.id().toString());
        checkout.addProperty("paymentId", receipt.paymentId().toString());
        checkout.addProperty("amountMinor", receipt.amount());
        checkout.addProperty("pickupReference", receipt.pickupReference());
        assertFalse(TakeawayPaymentDialog.receiptMatches(checkout, receipt));

        checkout.addProperty("status", "SUCCEEDED");
        assertTrue(TakeawayPaymentDialog.receiptMatches(checkout, receipt));
        checkout.addProperty("method", "MPESA");
        assertFalse(TakeawayPaymentDialog.receiptMatches(checkout, receipt));
        var mobile = new Payment.Receipt(receipt.id(), receipt.sessionId(), receipt.paymentId(), receipt.amount(),
                receipt.verifiedAt(), receipt.lines(), receipt.pickupReference(), Payment.Method.MPESA);
        assertTrue(TakeawayPaymentDialog.receiptMatches(checkout, mobile));
        checkout.addProperty("method", "CASH");
        checkout.addProperty("pickupReference", "T015");
        assertFalse(TakeawayPaymentDialog.receiptMatches(checkout, receipt));
        checkout.addProperty("pickupReference", receipt.pickupReference());
        checkout.addProperty("receiptId", UUID.randomUUID().toString());
        assertFalse(TakeawayPaymentDialog.receiptMatches(checkout, receipt));
    }
}
