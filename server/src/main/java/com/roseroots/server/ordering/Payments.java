package com.roseroots.server.ordering;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static com.roseroots.server.ordering.OrderingJson.*;
import static com.roseroots.server.ordering.OrderingProblem.*;
import static com.roseroots.server.ordering.OrderingSecurity.Actor;

@Service
@Profile("catalog")
class Payments {
    private final JdbcClient jdbc;
    private final OrderingService ordering;

    private final DarajaGateway daraja;

    Payments(JdbcClient jdbc, OrderingService ordering, DarajaGateway daraja) {
        this.daraja = daraja;
        this.jdbc = jdbc;
        this.ordering = ordering;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ObjectNode balance(Actor actor, UUID sessionId) {
        var visit = ordering.ownedSession(actor, sessionId, false);
        ordering.requireCurrentHistory(sessionId);
        var facts = facts(sessionId);
        var blocked = array();
        if (facts.dineIn() && facts.awaitingHandoff()) blocked.add("HANDOFF_REQUIRED");
        if (facts.held()) blocked.add("CHEF_DECISION_PENDING");
        if (facts.pending() != null) blocked.add("PAYMENT_PENDING");
        if (visit.status().equals("CLOSED")) blocked.add("SESSION_NOT_OPEN");
        if (facts.paid() > 0) blocked.add("ALREADY_SETTLED");
        else if (facts.payable() == 0) blocked.add("NOTHING_DUE");
        long applied = visit.paymentFirst() ? Math.min(facts.payable(), facts.paid()) : facts.paid();
        var result = object().put("sessionId", sessionId.toString()).put("billVersion", facts.version()).put("currency", "KES")
                .put("payableMinor", facts.payable()).put("settledMinor", applied)
                .put("outstandingMinor", facts.payable() - applied)
                .put("openAttemptId", facts.pending() == null ? null : facts.pending().toString());
        var settled = jdbc.sql("""
                SELECT p.id FROM payment_attempt p JOIN payment_receipt r
                  ON r.payment_id=p.id AND r.session_id=p.session_id
                WHERE p.session_id=:session AND p.status='SUCCEEDED' AND p.method IN ('CASH','MPESA')
                """).param("session", sessionId).query(UUID.class).optional();
        result.put("settledAttemptId", settled.map(UUID::toString).orElse(null));
        result.put("readyToFinish", visit.mode().equals("DINE_IN")
                ? settled.isPresent() && facts.payable() == facts.paid() && facts.pending() == null
                    && !facts.held() && !facts.awaitingHandoff() && !openAssistance(sessionId)
                : visit.status().equals("CLOSED"));
        if (visit.paymentFirst() && settled.isPresent()) {
            long refundDue = jdbc.sql("""
                    SELECT coalesce(sum(amount_minor),0) FROM takeaway_refund WHERE payment_id=:id AND returned_at IS NULL
                    """).param("id", settled.get()).query(Long.class).single();
            result.put("refundDueMinor", refundDue);
        }
        result.set("orders", orders(sessionId));
        result.set("blockedReasons", blocked);
        var methods = result.putArray("availableMethods").add("CASH");
        if (daraja.enabled() && DarajaGateway.chargeable(facts.payable())) methods.add("MPESA");
        return result;
    }

    @Transactional
    public OrderingService.Result start(Actor actor, UUID session, UUID key, String method, long expected, String phone) {
        var visit = ordering.ownedSession(actor, session, true);
        requireCurrentPaymentVisit(visit);
        if (TakeawayCheckout.required(jdbc, session)) {
            throw conflict("TAKEAWAY_PAYMENT_REQUIRED", "Use the Takeaway checkout.");
        }
        var replay = jdbc.sql(ATTEMPTS + " WHERE p.session_id=:session AND p.idempotency_key=:key")
                .param("session", session).param("key", key).query(Payments::attemptRow).optional();
        if (replay.isPresent()) {
            var saved = replay.get();
            if (!saved.method().equals(method) || saved.billVersion() != expected
                    || "MPESA".equals(method) && !java.util.Objects.equals(phone, darajaPhone(UUID.fromString(saved.id())))) {
                throw conflict("IDEMPOTENCY_CONFLICT", "The key was already used for a different payment request.");
            }
            return new OrderingService.Result(200, saved.json());
        }
        if (!method.equals("CASH") && !(method.equals("MPESA") && daraja.enabled())) throw new OrderingProblem(422, "PAYMENT_METHOD_UNAVAILABLE", "The payment method is not enabled.");
        var facts = facts(session);
        checkBill(facts, expected);
        if (facts.held()) throw conflict("CHEF_DECISION_PENDING", "A Chef decision is still outstanding.");
        if (facts.dineIn() && facts.awaitingHandoff()) {
            throw conflict("HANDOFF_REQUIRED", "Wait until all payable food has been served before paying.");
        }
        if (facts.pending() != null) throw conflict("PAYMENT_PENDING", "A payment is already pending for this visit.");
        if (facts.paid() > 0) throw conflict("ALREADY_SETTLED", "This visit already has a verified settlement.");
        if (facts.payable() == 0) throw conflict("NOTHING_DUE", "There is no payable balance.");
        if ("MPESA".equals(method)) daraja.validate(phone, facts.payable());
        UUID id = UUID.randomUUID();
        var snapshot = object();
        snapshot.set("orders", orders(session));
        snapshot.set("lines", lines(session));
        jdbc.sql("""
                INSERT INTO payment_attempt(id,session_id,idempotency_key,method,status,bill_version,amount_minor,currency,snapshot)
                VALUES (:id,:session,:key,:method,'PENDING',:bill,:amount,'KES',CAST(:snapshot AS jsonb))
                """).param("id", id).param("session", session).param("key", key).param("method", method)
                .param("bill", expected).param("amount", facts.payable()).param("snapshot", snapshot.toString()).update();
        audit(id, 1, "STARTED", actor.credentialId(), null, null);
        if ("MPESA".equals(method)) registerDaraja(jdbc, id, phone);
        return new OrderingService.Result(201, attempt(session, id).json());
    }

    ObjectNode read(Actor actor, UUID session, UUID id) {
        var visit = ordering.ownedSession(actor, session, false);
        if (visit.status().equals("CLOSED") && !receiptPending(jdbc, session)) throw OrderingProblem.missing();
        return attempt(session, id).json();
    }

    @Transactional
    public ObjectNode cancel(Actor actor, UUID session, UUID id, long expected) {
        requireCurrentPaymentVisit(ordering.ownedSession(actor, session, true));
        var payment = attempt(session, id);
        if ("MPESA".equals(payment.method()) && "PENDING".equals(payment.status()) && payment.version() == expected
                && jdbc.sql("UPDATE daraja_stk_payment SET dispatch_at=now() WHERE payment_id=:id AND dispatch_at IS NULL")
                        .param("id", id).update() == 1) {
            finishPayment(id, "CANCELLED");
            audit(id, expected + 1, "CANCELLATION_REQUESTED", actor.credentialId(), null, null);
            return attempt(session, id).json();
        }
        if (payment.method().equals("CASH") && isTakeawayCheckout(id)) {
            if (payment.status().equals("CANCELLED") && payment.version() == expected + 1) return payment.json();
            cancelUnpaidTakeaway(actor, payment, id, expected);
            return attempt(session, id).json();
        }
        if (payment.cancellationRequested() && payment.status().equals("PENDING") && payment.version() == expected + 1) {
            return payment.json();
        }
        pending(payment, expected);
        if (payment.cancellationRequested()) return payment.json();
        if (collection(id).isPresent()) throw conflict("CASH_ALREADY_COLLECTED", "Cash has been collected. Ask staff for assistance.");
        jdbc.sql("UPDATE payment_attempt SET cancellation_requested=true, version=version+1, updated_at=now() WHERE id=:id")
                .param("id", id).update();
        audit(id, expected + 1, "CANCELLATION_REQUESTED", actor.credentialId(), null, null);
        return attempt(session, id).json();
    }

    private void cancelUnpaidTakeaway(Actor actor, Attempt payment, UUID id, long expected) {
        pending(payment, expected);
        if (collection(id).isPresent()) throw conflict("CASH_ALREADY_COLLECTED", "Cash has been collected. Ask staff for assistance.");
        finishPayment(id, "CANCELLED");
        audit(id, expected + 1, "CASH_CANCELLED", actor.credentialId(), null, "Customer cancelled unpaid Takeaway checkout");
    }

    JsonNode receipt(Actor actor, UUID session, UUID id) {
        return jdbc.sql("""
                SELECT r.receipt::text FROM payment_receipt r JOIN dining_session s ON s.id=r.session_id
                WHERE r.id=:id AND r.session_id=:session AND s.terminal_id=:terminal
                  AND s.restaurant_id=:restaurant AND (s.status<>'CLOSED' OR EXISTS (
                    SELECT 1 FROM dining_session_closure c WHERE c.session_id=s.id
                      AND c.automatic_payment_id=r.payment_id AND c.receipt_dismissed_at IS NULL))
                  AND NOT EXISTS (SELECT 1 FROM dining_session newer WHERE newer.terminal_id=s.terminal_id
                      AND (newer.created_at, newer.id) > (s.created_at, s.id))
                """).param("terminal", actor.terminalId()).param("restaurant", actor.restaurantId())
                .param("id", id).param("session", session).query(String.class).optional().map(OrderingJson::parse)
                .orElseThrow(OrderingProblem::missing);
    }

    private static void requireCurrentPaymentVisit(OrderingService.Session visit) {
        if (visit.status().equals("CLOSED")) throw OrderingProblem.missing();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    JsonNode staffQueue(Actor actor) {
        var result = array();
        boolean waiter = actor != null && "WAITER".equals(actor.staffRole());
        var query = jdbc.sql(ATTEMPTS + """
                 JOIN dining_session s ON s.id=p.session_id
                 WHERE p.method='CASH'
                """ + (actor == null ? " AND (p.status='PENDING' OR (p.status='SUCCEEDED' AND EXISTS (SELECT 1 FROM cash_collection c WHERE c.payment_id=p.id)))"
                        : " AND p.status='PENDING'") + """
                """ + (actor == null ? "" : " AND s.restaurant_id=:restaurant")
                + (waiter ? " AND EXISTS (SELECT 1 FROM staff_account a WHERE a.id=:staff AND "
                        + StaffDuty.VISIT_COVERAGE + ")" : "")
                + " ORDER BY (p.status='PENDING') DESC,p.created_at DESC,p.id LIMIT 200");
        if (actor != null) query.param("restaurant", actor.restaurantId());
        if (waiter) query.param("staff", actor.staffId());
        query.query(Payments::attemptRow).list().forEach(payment -> result.add(actor == null ? managerPayment(payment) : staffPayment(payment)));
        return result;
    }

    private ObjectNode staffPayment(Attempt payment) {
        var result = payment.json();
        var session = UUID.fromString(payment.sessionId());
        String location = jdbc.sql("""
                SELECT jsonb_build_object('mode',mode,'tableNumber',table_number,
                    'pickupReference',pickup_reference)::text FROM dining_session WHERE id=:session
                """).param("session", session).query(String.class).single();
        result.set("service", parse(location));
        if (isTakeawayCheckout(UUID.fromString(payment.id()))) result.put("takeawayCheckout", true);
        result.set("orders", orders(session));
        collection(UUID.fromString(payment.id())).ifPresent(saved -> {
            result.put("cashCollected", true);
            result.set("collection", saved);
        });
        return result;
    }

    private ObjectNode managerPayment(Attempt payment) {
        var result = staffPayment(payment);
        if (payment.status().equals("SUCCEEDED")) {
            jdbc.sql("""
                    SELECT jsonb_build_object('manager', manager_username, 'reviewedAt', reviewed_at)::text
                    FROM cash_payment_review WHERE payment_id=:id
                    """).param("id", UUID.fromString(payment.id())).query(String.class).optional()
                    .ifPresent(review -> result.set("review", parse(review)));
        }
        return result;
    }

    private java.util.Optional<JsonNode> collection(UUID payment) {
        return jdbc.sql("""
                SELECT jsonb_build_object('collector',collector_name,'role',collector_role,'collectedAt',collected_at,
                    'receivedMinor',received_minor,'changeMinor',change_minor,'dueMinor',due_minor,
                    'paymentVersion',payment_version)::text FROM cash_collection WHERE payment_id=:payment
                """).param("payment", payment).query(String.class).optional().map(OrderingJson::parse);
    }

    @Transactional
    public ObjectNode collectCash(UUID id, long expected, long received, Actor actor, String manager) {
        UUID session = lockPaymentSession(id, actor == null ? null : actor.restaurantId());
        String role = actor == null ? "MANAGER" : actor.staffRole();
        String name = manager;
        if (actor != null) {
            if (!actor.personalSession() || !("WAITER".equals(role) || "SUPERVISOR".equals(role))) {
                throw new OrderingProblem(403, "FORBIDDEN", "A personal service staff session is required.");
            }
            if ("WAITER".equals(role)) StaffDuty.requireWaiter(jdbc, actor.staffId(), actor.restaurantId(), session);
            name = jdbc.sql("SELECT username FROM staff_account WHERE id=:staff")
                    .param("staff", actor.staffId()).query(String.class).single();
        }
        var payment = attempt(session, id);
        if (!payment.method().equals("CASH")) throw conflict("INVALID_TRANSITION", "Only cash can be collected here.");
        boolean takeaway = isTakeawayCheckout(id);
        var saved = collection(id);
        if (saved.isPresent()) {
            var record = saved.get();
            boolean sameTender = record.path("paymentVersion").asLong() == expected
                    && record.path("receivedMinor").asLong() == received;
            boolean sameCollector = record.path("collector").asText().equals(name)
                    && record.path("role").asText().equals(role);
            if (sameTender && (sameCollector || actor == null) && payment.status().equals("SUCCEEDED")) return staffPayment(payment);
            if (sameTender && payment.status().equals("PENDING") && (sameCollector || actor == null
                    || takeaway && "SUPERVISOR".equals(role))) {
                if (takeaway) return staffPayment(payment);
                validateCashSettlement(payment, expected, session);
                return settle(payment, session, id);
            }
            throw conflict("CASH_ALREADY_COLLECTED", "Cash collection has already been recorded.");
        }
        if (takeaway) {
            validateTakeawayCapture(payment, expected, session);
        } else {
            validateCashSettlement(payment, expected, session);
        }
        if (received < payment.amount()) {
            throw new OrderingProblem(422, "INSUFFICIENT_CASH", "Cash received must cover the exact amount due.");
        }
        jdbc.sql("""
                INSERT INTO cash_collection(payment_id,staff_id,collector_name,collector_role,due_minor,received_minor,payment_version)
                VALUES (:id,:staff,:name,:role,:due,:received,:version)
                """).param("id", id).param("staff", actor == null ? null : actor.staffId())
                .param("name", name).param("role", role).param("due", payment.amount())
                .param("received", received).param("version", expected).update();
        return takeaway ? staffPayment(payment) : settle(payment, session, id);
    }

    boolean isTakeawayCheckout(UUID payment) {
        return jdbc.sql("SELECT EXISTS(SELECT 1 FROM takeaway_checkout WHERE payment_id=:id)")
                .param("id", payment).query(Boolean.class).single();
    }

    private void validateTakeawayCapture(Attempt payment, long expected, UUID session) {
        pending(payment, expected);
        if (payment.cancellationRequested()) throw conflict("INVALID_TRANSITION", "The checkout cancellation is pending.");
        checkBill(facts(session), payment.billVersion());
    }

    private record TakeawayCapture(Actor terminal, JsonNode submission) {}

    @Transactional
    public ObjectNode finishTakeawayCapture(UUID id) {
        UUID session = lockPaymentSession(id);
        var payment = attempt(session, id);
        if (!isTakeawayCheckout(id) || collection(id).isEmpty()) throw OrderingProblem.missing();
        if (payment.status().equals("SUCCEEDED")) return staffPayment(payment);
        return admitPaidTakeaway(id, session, payment);
    }

    private ObjectNode admitPaidTakeaway(UUID id, UUID session, Attempt payment) {
        pending(payment, payment.version());
        TakeawayCapture capture = jdbc.sql("""
                SELECT c.terminal_credential_id,s.restaurant_id,s.terminal_id,c.submission::text
                FROM takeaway_checkout c JOIN dining_session s ON s.id=c.session_id WHERE c.payment_id=:id
                """).param("id", id).query((row, index) -> new TakeawayCapture(
                new Actor(row.getObject(1, UUID.class), row.getObject(2, UUID.class),
                        row.getObject(3, UUID.class), "TERMINAL", false, false),
                parse(row.getString(4)))).single();
        checkBill(facts(session), payment.billVersion());
        var result = ordering.acceptCapturedTakeaway(capture.terminal(), id, capture.submission());
        UUID order = id(result.body(), "id");
        if (facts(session).payable() != payment.amount()) throw conflict("BILL_VERSION_CONFLICT", "The accepted total changed.");
        jdbc.sql("""
                UPDATE payment_attempt SET snapshot=CAST(:snapshot AS jsonb),bill_version=:version WHERE id=:id
                """).param("id", id).param("version", facts(session).version())
                .param("snapshot", takeawayReceiptSnapshot(session).toString()).update();
        jdbc.sql("UPDATE takeaway_checkout SET accepted_order_id=:order WHERE payment_id=:id")
                .param("order", order).param("id", id).update();
        return settle(attempt(session, id), session, id);
    }

    static void registerDaraja(JdbcClient jdbc, UUID id, String phone) {
        jdbc.sql("INSERT INTO daraja_stk_payment (payment_id,phone) VALUES (:id,:phone)")
                .param("id", id).param("phone", phone).update();
    }

    private String darajaPhone(UUID id) {
        return jdbc.sql("SELECT phone FROM daraja_stk_payment WHERE payment_id=:id")
                .param("id", id).query(String.class).single();
    }

    boolean hasDarajaConfirmation(UUID id) {
        return jdbc.sql("SELECT EXISTS(SELECT 1 FROM daraja_stk_payment WHERE payment_id=:id AND confirmed_at IS NOT NULL)")
                .param("id", id).query(Boolean.class).single();
    }

    @Transactional
    public void confirmDaraja(UUID id, String reference) {
        UUID session = lockPaymentSession(id);
        var payment = attempt(session, id);
        if (!"MPESA".equals(payment.method()) || !"PENDING".equals(payment.status())) return;
        jdbc.sql("""
                UPDATE daraja_stk_payment SET confirmed_at=COALESCE(confirmed_at,now()),
                    receipt_number=COALESCE(receipt_number,:reference) WHERE payment_id=:id
                """).param("id", id).param("reference", reference).update();
    }

    @Transactional
    public void failDaraja(UUID id, String status) {
        UUID session = lockPaymentSession(id);
        var payment = attempt(session, id);
        if ("MPESA".equals(payment.method()) && "PENDING".equals(payment.status()) && !hasDarajaConfirmation(id)) {
            finishPayment(id, status);
        }
    }

    @Transactional
    public void finishDaraja(UUID id) {
        UUID session = lockPaymentSession(id);
        var payment = attempt(session, id);
        if (!"MPESA".equals(payment.method()) || !"PENDING".equals(payment.status()) || !hasDarajaConfirmation(id)) return;
        if (isTakeawayCheckout(id)) {
            admitPaidTakeaway(id, session, payment);
            return;
        }
        var facts = facts(session);
        checkBill(facts, payment.billVersion());
        if (facts.held() || facts.dineIn() && facts.awaitingHandoff() || facts.payable() != payment.amount()) {
            throw conflict("PAYMENT_NOT_READY", "The current bill cannot safely be settled.");
        }
        settle(payment, session, id);
    }

    private ObjectNode takeawayReceiptSnapshot(UUID session) {
        var snapshot = object();
        snapshot.set("orders", orders(session));
        snapshot.set("lines", lines(session));
        return snapshot;
    }

    private void validateCashSettlement(Attempt payment, long expected, UUID session) {
        pending(payment, expected);
        if (!payment.method().equals("CASH") || payment.cancellationRequested()) {
            throw conflict("INVALID_TRANSITION", "Only pending cash without a cancellation request can be collected.");
        }
        var facts = facts(session);
        checkBill(facts, payment.billVersion());
        if (facts.held()) throw conflict("CHEF_DECISION_PENDING", "A Chef decision is still outstanding.");
        if (facts.dineIn() && facts.awaitingHandoff()) {
            throw conflict("HANDOFF_REQUIRED", "Wait until all payable food has been served before paying.");
        }
        if (payment.amount() != facts.payable()) {
            throw conflict("BILL_VERSION_CONFLICT", "Review the current payable balance.");
        }
    }

    @Transactional
    public ObjectNode reviewCash(UUID id, long expected, long reviewedBill, String manager) {
        UUID session = lockPaymentSession(id);
        var payment = attempt(session, id);
        if (!payment.method().equals("CASH") || !payment.status().equals("SUCCEEDED") || collection(id).isEmpty()) {
            throw conflict("CASH_SETTLEMENT_REQUIRED", "Only settled cash collections can be reviewed.");
        }
        if (payment.version() != expected || payment.billVersion() != reviewedBill) {
            throw conflict("VERSION_CONFLICT", "Reload the settled payment before reviewing.");
        }
        jdbc.sql("""
                INSERT INTO cash_payment_review(payment_id,manager_username)
                VALUES (:id,:manager) ON CONFLICT (payment_id) DO NOTHING
                """).param("id", id).param("manager", manager).update();
        return managerPayment(payment);
    }

    private ObjectNode settle(Attempt payment, UUID session, UUID id) {
        var now = Instant.now();
        UUID receiptId = UUID.randomUUID();
        var receipt = object().put("id", receiptId.toString()).put("sessionId", session.toString())
                .put("paymentId", id.toString()).put("method", payment.method()).put("currency", "KES")
                .put("amountMinor", payment.amount()).put("verifiedAt", now.toString());
        var service = jdbc.sql("""
                SELECT jsonb_build_object('mode', mode, 'tableNumber', table_number, 'pickupReference', pickup_reference)::text
                FROM dining_session WHERE id=:session
                """).param("session", session).query(String.class).single();
        receipt.set("service", parse(service));
        if ("MPESA".equals(payment.method())) {
            DarajaGateway.includeCharge(receipt, payment.amount());
            jdbc.sql("SELECT receipt_number FROM daraja_stk_payment WHERE payment_id=:id")
                    .param("id", id).query(String.class).optional()
                    .ifPresent(number -> receipt.put("mpesaReceiptNumber", number));
        }
        receipt.set("orders", payment.snapshot().path("orders"));
        receipt.set("lines", payment.snapshot().path("lines"));
        finishPayment(id, "SUCCEEDED");
        jdbc.sql("""
                INSERT INTO payment_receipt(id,session_id,payment_id,verified_at,receipt)
                VALUES (:id,:session,:payment,:now,CAST(:receipt AS jsonb))
                """).param("id", receiptId).param("session", session).param("payment", id)
                .param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC)).param("receipt", receipt.toString()).update();
        advanceBill(jdbc, session);
        autoClose(jdbc, session);
        return staffPayment(attempt(session, id));
    }

    @Transactional
    public ObjectNode resolveCash(UUID id, long expected, String status, String reason, String manager) {
        UUID session = lockPaymentSession(id);
        var payment = attempt(session, id);
        pending(payment, expected);
        if (!payment.method().equals("CASH") || status.equals("CANCELLED") && !payment.cancellationRequested()) {
            throw conflict("INVALID_TRANSITION", "Cancellation requires a recorded request for an uncollected cash payment.");
        }
        if (collection(id).isPresent()) throw conflict("CASH_ALREADY_COLLECTED", "Collected cash cannot be marked uncollected.");
        finishPayment(id, status);
        audit(id, expected + 1, "CASH_" + status, null, manager, reason);
        return attempt(session, id).json();
    }

    @Transactional
    public ObjectNode close(UUID session, long expected, String manager) {
        return close(session, expected, manager, null);
    }

    @Transactional
    public ObjectNode closeOwned(Actor actor, UUID session, long expected) {
        ordering.ownedSession(actor, session, true);
        return close(session, expected, null, actor.credentialId());
    }

    @Transactional
    public ObjectNode resetOwned(Actor actor, UUID session, long expected) {
        ordering.ownedSession(actor, session, true);
        var facts = facts(session);
        checkBill(facts, expected);
        if (facts.pending() != null) {
            var pending = attempt(session, facts.pending());
            if (!isTakeawayCheckout(facts.pending()) || !pending.method().equals("CASH") || pending.cashCollected()) {
                throw conflict("PAYMENT_PENDING", "Resolve the pending payment first.");
            }
            cancelUnpaidTakeaway(actor, pending, facts.pending(), pending.version());
        }
        if (facts.paid() != 0) throw conflict("USE_FINISH_VISIT", "Use Finish Visit for a paid visit.");
        var itemStates = jdbc.sql("""
                SELECT DISTINCT i.preparation_status FROM accepted_order_item i
                JOIN accepted_order o ON o.id=i.order_id
                WHERE o.session_id=:id AND i.preparation_status <> 'CANCELLED'
                """).param("id", session).query(String.class).list();
        if (itemStates.contains("PREPARING")) throw conflict("RESET_PREPARING", "Preparation has started.");
        if (facts.awaitingHandoff() && itemStates.contains("READY")) {
            throw conflict("HANDOFF_REQUIRED", "Food must be served or collected.");
        }
        if (itemStates.stream().anyMatch(state -> !state.equals("RECEIVED"))) {
            throw conflict("USE_FINISH_VISIT", "Finish service and settlement in My Orders.");
        }
        ordering.cancelUnstartedVisitItems(actor, session);
        var remaining = facts(session);
        if (remaining.payable() != 0 || jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM assistance_request WHERE session_id=:id AND status <> 'COMPLETED')
                    OR EXISTS(SELECT 1 FROM accepted_order WHERE session_id=:id AND status <> 'CANCELLED')
                """).param("id", session).query(Boolean.class).single()) {
            throw conflict("VISIT_NOT_COMPLETE", "The visit still has outstanding obligations.");
        }
        return close(session, remaining.version(), null, actor.credentialId(), true);
    }

    private ObjectNode close(UUID session, long expected, String manager, UUID credential) {
        return close(session, expected, manager, credential, false);
    }

    private ObjectNode close(UUID session, long expected, String manager, UUID credential, boolean reset) {
        String status = jdbc.sql("SELECT status FROM dining_session WHERE id=:id FOR UPDATE")
                .param("id", session).query(String.class).optional().orElseThrow(OrderingProblem::missing);
        var facts = facts(session);
        checkBill(facts, expected);
        if (facts.held()) throw conflict("CHEF_DECISION_PENDING", "A Chef decision is still outstanding.");
        if (facts.pending() != null) throw conflict("PAYMENT_PENDING", "The visit still has a pending payment.");
        if (facts.payable() != facts.paid()) throw conflict("OUTSTANDING_BALANCE", "Settle the outstanding balance before closing.");
        if (facts.awaitingHandoff()) throw conflict("HANDOFF_REQUIRED", "Payable food must be served or collected before closing.");
        if (!status.equals("CLOSED")) {
            if (credential != null && !reset && (facts.paid() <= 0 || openAssistance(session))) {
                throw conflict("VISIT_NOT_COMPLETE", "A verified settlement and completed assistance are required.");
            }
            recordClosure(jdbc, session, manager, credential);
        }
        if (credential != null) {
            jdbc.sql("""
                    UPDATE dining_session_closure SET receipt_dismissed_at=now()
                    WHERE session_id=:id AND automatic_payment_id IS NOT NULL AND receipt_dismissed_at IS NULL
                    """).param("id", session).update();
        }
        var closed = jdbc.sql("SELECT closed_at FROM dining_session WHERE id=:id").param("id", session).query(OffsetDateTime.class).single();
        return object().put("sessionId", session.toString()).put("status", "CLOSED").put("billVersion", expected)
                .put("closedAt", closed.toInstant().toString());
    }

    private boolean openAssistance(UUID session) {
        return jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM assistance_request WHERE session_id=:id AND status <> 'COMPLETED')
                """).param("id", session).query(Boolean.class).single();
    }

    static void recordClosure(JdbcClient jdbc, UUID session, String manager, UUID credential) {
        jdbc.sql("UPDATE dining_session SET status='CLOSED',closed_at=now() WHERE id=:id")
                .param("id", session).update();
        jdbc.sql("""
                INSERT INTO dining_session_closure(session_id,manager_username,terminal_credential_id,bill_version,closed_at)
                SELECT id,:manager,:credential,bill_version,closed_at FROM dining_session WHERE id=:id
                """).param("id", session).param("manager", manager).param("credential", credential).update();
    }

    static boolean receiptPending(JdbcClient jdbc, UUID session) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM dining_session_closure c JOIN dining_session s ON s.id=c.session_id
                    WHERE s.id=:id AND c.automatic_payment_id IS NOT NULL AND c.receipt_dismissed_at IS NULL
                    AND NOT EXISTS (SELECT 1 FROM dining_session newer WHERE newer.terminal_id=s.terminal_id
                        AND (newer.created_at,newer.id)>(s.created_at,s.id)))
                """).param("id", session).query(Boolean.class).single();
    }

    // Callers already hold the dining-session row lock.
    static boolean autoClose(JdbcClient jdbc, UUID session) {
        return jdbc.sql("""
                WITH eligible AS (
                    SELECT s.id,p.id AS payment_id FROM dining_session s
                    JOIN payment_attempt p ON p.session_id=s.id AND p.status='SUCCEEDED'
                    JOIN payment_receipt r ON r.payment_id=p.id AND r.session_id=s.id
                    WHERE s.id=:id AND s.status<>'CLOSED' AND (s.mode<>'DINE_IN' OR EXISTS (
                          SELECT 1 FROM dining_session newer WHERE newer.terminal_id=s.terminal_id
                            AND (newer.created_at,newer.id)>(s.created_at,s.id)))
                      AND p.amount_minor - COALESCE((SELECT sum(amount_minor) FROM takeaway_refund f
                          WHERE f.payment_id=p.id AND f.returned_at IS NOT NULL),0)
                          =(SELECT coalesce(sum(payable_minor),0) FROM accepted_order WHERE session_id=s.id)
                      AND NOT EXISTS(SELECT 1 FROM assistance_request a WHERE a.session_id=s.id AND a.status<>'COMPLETED')
                      AND NOT EXISTS(SELECT 1 FROM payment_attempt q WHERE q.session_id=s.id AND q.status='PENDING')
                      AND NOT EXISTS(SELECT 1 FROM accepted_order o JOIN accepted_order_item i ON i.order_id=o.id
                        WHERE o.session_id=s.id AND (i.preparation_status NOT IN ('CANCELLED',CASE s.mode WHEN 'DINE_IN' THEN 'SERVED' ELSE 'COLLECTED' END)
                          OR i.preparation_status <> 'CANCELLED' AND i.allergy_review_status
                            NOT IN ('NOT_REQUIRED','APPROVED_FOR_PREPARATION','DECLINED')))
                ), closed AS (
                    UPDATE dining_session s SET status='CLOSED',closed_at=now() FROM eligible e
                    WHERE s.id=e.id RETURNING s.id,s.bill_version,s.closed_at,e.payment_id
                )
                INSERT INTO dining_session_closure(session_id,automatic_payment_id,bill_version,closed_at)
                SELECT id,payment_id,bill_version,closed_at FROM closed
                """).param("id", session).update() != 0;
    }

    static void requireMutable(JdbcClient jdbc, UUID session) {
        var state = jdbc.sql("SELECT status FROM payment_attempt WHERE session_id=:id AND status IN ('PENDING','SUCCEEDED')")
                .param("id", session).query(String.class).optional();
        state.ifPresent(value -> {
            throw value.equals("PENDING") ? conflict("PAYMENT_PENDING", "The payable snapshot is locked by an unresolved payment.")
                    : conflict("ALREADY_SETTLED", "The settled visit cannot accept further payable changes.");
        });
    }

    static void advanceBill(JdbcClient jdbc, UUID session) {
        jdbc.sql("UPDATE dining_session SET bill_version=bill_version+1 WHERE id=:id").param("id", session).update();
    }

    private UUID lockPaymentSession(UUID id) {
        return lockPaymentSession(id, null);
    }

    private UUID lockPaymentSession(UUID id, UUID restaurant) {
        var query = jdbc.sql("SELECT s.id FROM payment_attempt p JOIN dining_session s ON s.id=p.session_id "
                + "WHERE p.id=:id" + (restaurant == null ? "" : " AND s.restaurant_id=:restaurant") + " FOR UPDATE OF s")
                .param("id", id);
        if (restaurant != null) query.param("restaurant", restaurant);
        return query.query(UUID.class).optional().orElseThrow(OrderingProblem::missing);
    }

    private Facts facts(UUID session) {
        return jdbc.sql("""
                SELECT s.bill_version,
                    coalesce((SELECT sum(payable_minor) FROM accepted_order WHERE session_id=s.id),0) AS payable,
                    coalesce((SELECT sum(amount_minor) FROM payment_attempt WHERE session_id=s.id AND status='SUCCEEDED'),0) AS paid,
                    (SELECT id FROM payment_attempt WHERE session_id=s.id AND status='PENDING') AS pending,
                    EXISTS(SELECT 1 FROM accepted_order o JOIN accepted_order_item i ON i.order_id=o.id
                        WHERE o.session_id=s.id AND i.preparation_status <> 'CANCELLED'
                        AND i.allergy_review_status NOT IN ('NOT_REQUIRED','APPROVED_FOR_PREPARATION','DECLINED')) AS held,
                    EXISTS(SELECT 1 FROM accepted_order o JOIN accepted_order_item i ON i.order_id=o.id
                        WHERE o.session_id=s.id AND i.preparation_status NOT IN ('CANCELLED',CASE s.mode WHEN 'DINE_IN' THEN 'SERVED' ELSE 'COLLECTED' END)) AS awaiting_handoff,
                    s.mode='DINE_IN' AS dine_in
                FROM dining_session s WHERE s.id=:session
                """).param("session", session).query((row, index) -> new Facts(row.getLong(1), row.getLong(2), row.getLong(3),
                        row.getObject(4, UUID.class), row.getBoolean(5), row.getBoolean(6), row.getBoolean(7))).single();
    }

    private JsonNode orders(UUID session) {
        return parse(jdbc.sql("""
                SELECT coalesce(jsonb_agg(jsonb_build_object('orderId',id,'orderNumber','#'||sequence,'amountMinor',payable_minor) ORDER BY sequence),'[]'::jsonb)::text
                FROM accepted_order WHERE session_id=:session AND payable_minor > 0
                """).param("session", session).query(String.class).single());
    }

    private JsonNode lines(UUID session) {
        return parse(jdbc.sql("""
                SELECT coalesce(jsonb_agg(jsonb_build_object('orderId',o.id,'itemId',i.id,'pricing',i.pricing)
                    ORDER BY o.sequence,i.position),'[]'::jsonb)::text
                FROM accepted_order o JOIN accepted_order_item i ON i.order_id=o.id
                WHERE o.session_id=:session AND i.preparation_status <> 'CANCELLED'
                """).param("session", session).query(String.class).single());
    }

    private void finishPayment(UUID id, String status) {
        jdbc.sql("UPDATE payment_attempt SET status=:status, version=version+1, updated_at=now() WHERE id=:id")
                .param("id", id).param("status", status).update();
    }

    private void audit(UUID id, long version, String event, UUID terminal, String manager, String reason) {
        jdbc.sql("""
                INSERT INTO payment_audit(payment_id,version,event,terminal_credential_id,manager_username,reason)
                VALUES (:id,:version,:event,:terminal,:manager,:reason)
                """).param("id", id).param("version", version).param("event", event).param("terminal", terminal)
                .param("manager", manager).param("reason", reason).update();
    }

    private static void pending(Attempt payment, long expected) {
        if (payment.version() != expected) throw conflict("VERSION_CONFLICT", "Reload the current payment attempt first.");
        if (!payment.status().equals("PENDING")) throw conflict("INVALID_TRANSITION", "The payment has reached a final state.");
    }

    private static void checkBill(Facts facts, long expected) {
        if (facts.version() != expected) throw conflict("BILL_VERSION_CONFLICT", "Review the current payable balance first.");
    }

    private Attempt attempt(UUID session, UUID id) {
        return jdbc.sql(ATTEMPTS + " WHERE p.session_id=:session AND p.id=:id").param("session", session).param("id", id)
                .query(Payments::attemptRow).optional().orElseThrow(OrderingProblem::missing);
    }

    private static final String ATTEMPTS = "SELECT p.*,r.id AS receipt_id,r.receipt->>'mpesaReceiptNumber' AS mpesa_receipt_number,EXISTS(SELECT 1 FROM cash_collection c WHERE c.payment_id=p.id) AS cash_collected FROM payment_attempt p LEFT JOIN payment_receipt r ON r.payment_id=p.id";

    private static Attempt attemptRow(ResultSet row, int index) throws SQLException {
        return new Attempt(row.getString("id"), row.getString("session_id"), row.getString("method"), row.getString("status"),
                row.getLong("bill_version"), row.getLong("version"), row.getLong("amount_minor"),
                row.getObject("created_at", OffsetDateTime.class).toInstant(), row.getObject("updated_at", OffsetDateTime.class).toInstant(),
                row.getBoolean("cancellation_requested"), row.getString("receipt_id"), parse(row.getString("snapshot")), row.getBoolean("cash_collected"), row.getString("mpesa_receipt_number"));
    }

    private record Facts(long version, long payable, long paid, UUID pending, boolean held, boolean awaitingHandoff, boolean dineIn) {}

    private record Attempt(String id, String sessionId, String method, String status, long billVersion, long version,
                           long amount, Instant created, Instant updated, boolean cancellationRequested, String receipt, JsonNode snapshot, boolean cashCollected,
                           String mpesaReceiptNumber) {
        ObjectNode json() {
            var result = object().put("id", id).put("sessionId", sessionId).put("method", method).put("status", status).put("currency", "KES")
                    .put("billVersion", billVersion).put("version", version).put("amountMinor", amount).put("createdAt", created.toString())
                    .put("updatedAt", updated.toString()).put("cancellationRequested", cancellationRequested).put("receiptId", receipt).put("cashCollected", cashCollected);
            if ("MPESA".equals(method)) DarajaGateway.includeCharge(result, amount);
            if (mpesaReceiptNumber != null) result.put("mpesaReceiptNumber", mpesaReceiptNumber);
            return result;
        }
    }
}
