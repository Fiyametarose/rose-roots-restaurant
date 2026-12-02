package com.roseroots.customer.models;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

public final class Payment {
    private Payment() {}

    public enum Method {
        CASH, MPESA;

        public String labelKey() { return this == CASH ? "pay.methodCash" : "pay.methodMpesa"; }
    }

    public static long mpesaCharge(long billMinor) {
        return (billMinor + 99) / 100 * 100;
    }

    public static String kenyanPhone(String input) {
        var phone = input.strip().replace(" ", "").replace("-", "");
        if (phone.startsWith("+")) phone = phone.substring(1);
        if (phone.matches("0[17][0-9]{8}")) phone = "254" + phone.substring(1);
        return phone.matches("254[17][0-9]{8}") ? phone : null;
    }

    public enum Status { PENDING, SUCCEEDED, FAILED, CANCELLED }

    public record Balance(UUID sessionId, long billVersion, long payable, long settled, long outstanding,
                          Set<String> blocked, UUID openAttempt, UUID settledAttempt, boolean cashAvailable,
                          boolean readyToFinish, boolean mpesaAvailable) {
        public Balance(UUID sessionId, long billVersion, long payable, long settled, long outstanding,
                       Set<String> blocked, UUID openAttempt, UUID settledAttempt, boolean cashAvailable,
                       boolean readyToFinish) {
            this(sessionId, billVersion, payable, settled, outstanding, blocked, openAttempt, settledAttempt,
                    cashAvailable, readyToFinish, false);
        }
        public Balance(UUID sessionId, long billVersion, long payable, long settled, long outstanding,
                       Set<String> blocked, UUID openAttempt, UUID settledAttempt, boolean cashAvailable) {
            this(sessionId, billVersion, payable, settled, outstanding, blocked, openAttempt, settledAttempt,
                    cashAvailable, blocked.contains("SESSION_NOT_OPEN"));
        }
        public Balance(UUID sessionId, long billVersion, long payable, long settled, long outstanding,
                       Set<String> blocked, UUID openAttempt, boolean cashAvailable) {
            this(sessionId, billVersion, payable, settled, outstanding, blocked, openAttempt, null, cashAvailable);
        }
        public Balance { blocked = Set.copyOf(blocked); }
        public boolean canStart() {
            return canStart(Method.CASH) || canStart(Method.MPESA);
        }

        public boolean canStart(Method method) {
            return (method == Method.CASH ? cashAvailable : mpesaAvailable)
                    && outstanding > 0 && blocked.isEmpty() && openAttempt == null;
        }
    }

    public record Attempt(UUID id, UUID sessionId, Status status, long billVersion, long version,
                          long amount, boolean cancellationRequested, UUID receiptId, boolean cashCollected, Method method) {
        public Attempt(UUID id, UUID sessionId, Status status, long billVersion, long version,
                       long amount, boolean cancellationRequested, UUID receiptId, boolean cashCollected) {
            this(id, sessionId, status, billVersion, version, amount, cancellationRequested, receiptId, cashCollected, Method.CASH);
        }
        public Attempt(UUID id, UUID sessionId, Status status, long billVersion, long version,
                       long amount, boolean cancellationRequested, UUID receiptId) {
            this(id, sessionId, status, billVersion, version, amount, cancellationRequested, receiptId, false);
        }
    }

    public record Line(UUID orderId, UUID itemId, Ordering.Price price) {}

    public record Receipt(UUID id, UUID sessionId, UUID paymentId, long amount, Instant verifiedAt,
                          List<Line> lines, String pickupReference, Method method, String mpesaReceiptNumber, long chargedMinor) {
        public Receipt(UUID id, UUID sessionId, UUID paymentId, long amount, Instant verifiedAt,
                       List<Line> lines, String pickupReference, Method method, String mpesaReceiptNumber) {
            this(id, sessionId, paymentId, amount, verifiedAt, lines, pickupReference, method, mpesaReceiptNumber, amount);
        }
        public Receipt(UUID id, UUID sessionId, UUID paymentId, long amount, Instant verifiedAt,
                       List<Line> lines, String pickupReference, Method method) {
            this(id, sessionId, paymentId, amount, verifiedAt, lines, pickupReference, method, null);
        }
        public Receipt(UUID id, UUID sessionId, UUID paymentId, long amount, Instant verifiedAt,
                       List<Line> lines, String pickupReference) {
            this(id, sessionId, paymentId, amount, verifiedAt, lines, pickupReference, Method.CASH);
        }
        public Receipt(UUID id, UUID sessionId, UUID paymentId, long amount, Instant verifiedAt, List<Line> lines) {
            this(id, sessionId, paymentId, amount, verifiedAt, lines, null);
        }
        public Receipt { lines = List.copyOf(lines); }
    }
}
