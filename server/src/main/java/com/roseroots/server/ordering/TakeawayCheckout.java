package com.roseroots.server.ordering;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Locale;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static com.roseroots.server.ordering.OrderingJson.*;
import static com.roseroots.server.ordering.OrderingProblem.*;
import static com.roseroots.server.ordering.OrderingSecurity.Actor;

@Service
@Profile("catalog")
class TakeawayCheckout {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final BCryptPasswordEncoder PROOF_HASH = new BCryptPasswordEncoder(10);
    private final JdbcClient jdbc;
    private final OrderingService ordering;

    private final DarajaGateway daraja;

    TakeawayCheckout(JdbcClient jdbc, OrderingService ordering, DarajaGateway daraja) {
        this.daraja = daraja;
        this.jdbc = jdbc;
        this.ordering = ordering;
    }

    static boolean required(JdbcClient jdbc, UUID session) {
        return jdbc.sql("SELECT takeaway_payment_first FROM dining_session WHERE id=:id")
                .param("id", session).query(Boolean.class).single();
    }

    @Transactional
    public ObjectNode stage(Actor actor, UUID session, JsonNode submission, String bearer, String method, String phone) {
        var visit = ordering.ownedSession(actor, session, true);
        if (!required(jdbc, session) || !session.equals(id(submission, "sessionId"))) throw missing();
        var existing = jdbc.sql("SELECT submission::text FROM takeaway_checkout WHERE session_id=:id")
                .param("id", session).query(String.class).optional();
        if (existing.isPresent()) {
            boolean samePayment = jdbc.sql("""
                    SELECT p.method,d.phone FROM takeaway_checkout c JOIN payment_attempt p ON p.id=c.payment_id
                    LEFT JOIN daraja_stk_payment d ON d.payment_id=p.id WHERE c.session_id=:id
                    """).param("id", session).query((row,n) -> method.equals(row.getString(1))
                            && java.util.Objects.equals(phone,row.getString(2))).single();
            if (!samePayment || !canonical(parse(existing.get())).equals(canonical(submission))) {
                throw conflict("CHECKOUT_EXISTS", "Resume the existing checkout first.");
            }
            return read(actor, session, bearer);
        }
        visit.requireOpen(Instant.now());
        Payments.requireMutable(jdbc, session);
        var valid = ordering.validateCheckout(visit, submission, false);
        long amount = valid.price().subtotal();
        if (amount <= 0) throw conflict("NOTHING_DUE", "The checkout has no payable balance.");
        if ("MPESA".equals(method)) daraja.validate(phone, amount);
        UUID payment = UUID.randomUUID();
        var pin = String.format(Locale.ROOT, "%06d", RANDOM.nextInt(1_000_000));
        var proof = Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes(18));
        var encrypted = encrypt(pin + ":" + proof, bearer, session);
        jdbc.sql("""
                INSERT INTO payment_attempt(id,session_id,idempotency_key,method,status,bill_version,amount_minor,currency,snapshot)
                SELECT :payment,id,:payment,:method,'PENDING',bill_version,:amount,'KES','{}'::jsonb
                FROM dining_session WHERE id=:session
                """).param("payment", payment).param("session", session).param("amount", amount).param("method", method).update();
        if ("MPESA".equals(method)) Payments.registerDaraja(jdbc, payment, phone);
        jdbc.sql("""
                INSERT INTO payment_audit(payment_id,version,event,terminal_credential_id)
                VALUES (:payment,1,'STARTED',:actor)
                """).param("payment", payment).param("actor", actor.credentialId()).update();
        jdbc.sql("""
                INSERT INTO takeaway_checkout(session_id,quote_id,payment_id,terminal_credential_id,submission,
                    pin_hash,recovery_hash,secret_cipher)
                VALUES (:session,:quote,:payment,:terminal,CAST(:submission AS jsonb),:pin,:proof,:cipher)
                """).param("session", session).param("quote", id(submission, "quoteId")).param("payment", payment)
                .param("terminal", actor.credentialId()).param("submission", submission.toString())
                .param("pin", PROOF_HASH.encode(pin)).param("proof", PROOF_HASH.encode(proof)).param("cipher", encrypted).update();
        return read(actor, session, bearer);
    }

    public ObjectNode read(Actor actor, UUID session, String bearer) {
        ordering.ownedSession(actor, session, false);
        return jdbc.sql("""
                SELECT p.id,p.status,p.amount_minor,p.version,c.accepted_order_id,s.pickup_reference,p.method,
                    c.secret_cipher, c.terminal_credential_id, r.id AS receipt_id, p.cancellation_requested,
                    (SELECT coalesce(sum(f.amount_minor),0) FROM takeaway_refund f WHERE f.payment_id=p.id
                        AND f.returned_at IS NULL) AS refund_due,
                    EXISTS(SELECT 1 FROM cash_collection t WHERE t.payment_id=p.id) AS captured
                FROM takeaway_checkout c JOIN dining_session s ON s.id=c.session_id
                JOIN payment_attempt p ON p.id=c.payment_id LEFT JOIN payment_receipt r ON r.payment_id=p.id
                WHERE c.session_id=:id
                """).param("id", session).query((row, index) -> {
                    var result = object().put("sessionId", session.toString()).put("paymentId", row.getString("id"))
                            .put("status", row.getString("status")).put("method", row.getString("method")).put("amountMinor", row.getLong("amount_minor"))
                            .put("version", row.getLong("version")).put("orderId", row.getString("accepted_order_id"))
                            .put("pickupReference", row.getString("pickup_reference"))
                            .put("receiptId", row.getString("receipt_id")).put("cashCaptured", row.getBoolean("captured"))
                            .put("cancellationRequested", row.getBoolean("cancellation_requested"))
                            .put("refundDueMinor", row.getLong("refund_due"));
                    if ("MPESA".equals(row.getString("method"))) {
                        DarajaGateway.includeCharge(result, row.getLong("amount_minor"));
                    }
                    if ("SUCCEEDED".equals(row.getString("status")) && actor.credentialId().equals(
                            row.getObject("terminal_credential_id", UUID.class))) {
                        String[] secret = decrypt(row.getBytes("secret_cipher"), bearer, session).split(":", 2);
                        result.put("pin", secret[0]).put("receiptProof", secret[1]);
                    }
                    return result;
                }).optional().orElseThrow(OrderingProblem::missing);
    }

    @Transactional
    public void release(Actor actor, UUID session) {
        var existing = jdbc.sql("""
                SELECT s.terminal_released_at IS NOT NULL
                FROM dining_session s JOIN takeaway_checkout c ON c.session_id=s.id
                JOIN payment_attempt p ON p.id=c.payment_id JOIN payment_receipt r ON r.payment_id=p.id
                WHERE s.id=:id AND s.terminal_id=:terminal AND s.restaurant_id=:restaurant
                    AND s.takeaway_payment_first AND c.accepted_order_id IS NOT NULL AND p.status='SUCCEEDED'
                FOR UPDATE OF s
                """).param("id", session).param("terminal", actor.terminalId()).param("restaurant", actor.restaurantId())
                .query(Boolean.class).optional().orElseThrow(OrderingProblem::missing);
        if (!existing) {
            jdbc.sql("UPDATE dining_session SET terminal_released_at=now() WHERE id=:id").param("id", session).update();
        }
    }

    JsonNode refunds(Actor actor) {
        boolean waiter = actor != null && "WAITER".equals(actor.staffRole());
        var query = jdbc.sql("""
                SELECT r.item_id, r.amount_minor, i.pricing->>'name', s.pickup_reference,
                    r.returned_at,r.returned_name,r.returned_role,p.method,r.return_reason
                FROM takeaway_refund r JOIN accepted_order_item i ON i.id=r.item_id
                JOIN accepted_order o ON o.id=i.order_id JOIN dining_session s ON s.id=o.session_id
                JOIN payment_attempt p ON p.id=r.payment_id
                WHERE p.method IN ('CASH','MPESA') AND p.status='SUCCEEDED'
                """ + (actor == null ? "" : " AND r.returned_at IS NULL AND s.restaurant_id=:restaurant")
                + (waiter ? " AND EXISTS (SELECT 1 FROM staff_account a WHERE a.id=:staff AND "
                        + StaffDuty.VISIT_COVERAGE + ")" : "") + " ORDER BY (r.returned_at IS NOT NULL),r.created_at,r.item_id LIMIT 200");
        if (actor != null) query.param("restaurant", actor.restaurantId());
        if (waiter) query.param("staff", actor.staffId());
        var result = array();
        query.query((row, n) -> object().put("itemId", row.getString(1)).put("amountMinor", row.getLong(2))
                .put("dish", row.getString(3)).put("pickupReference", row.getString(4))
                .put("returnedAt", row.getObject(5, java.time.OffsetDateTime.class) == null ? null
                        : row.getObject(5, java.time.OffsetDateTime.class).toInstant().toString())
                .put("returnedBy", row.getString(6)).put("returnedRole", row.getString(7))
                .put("originalMethod", row.getString(8)).put("reason", row.getString(9))).list().forEach(result::add);
        return result;
    }

    private record RefundScope(UUID session, String method, long amount, long bill, UUID payment) {}

    @Transactional
    public ObjectNode returnCash(Actor actor, String manager, UUID item, String reason, boolean confirmed) {
        var refund = jdbc.sql("""
                SELECT s.id,p.method,r.amount_minor,p.amount_minor,p.id FROM takeaway_refund r JOIN accepted_order_item i ON i.id=r.item_id
                JOIN accepted_order o ON o.id=i.order_id JOIN dining_session s ON s.id=o.session_id
                JOIN payment_attempt p ON p.id=r.payment_id
                JOIN takeaway_checkout t ON t.payment_id=p.id AND t.accepted_order_id=o.id AND t.session_id=s.id
                JOIN payment_receipt pr ON pr.payment_id=p.id AND pr.session_id=s.id
                WHERE r.item_id=:item AND p.method IN ('CASH','MPESA') AND p.status='SUCCEEDED'
                  AND i.preparation_status='CANCELLED'
                """ + (actor == null ? "" : " AND s.restaurant_id=:restaurant") + " FOR UPDATE OF s")
                .param("item", item).params(actor == null ? java.util.Map.of() : java.util.Map.of("restaurant", actor.restaurantId()))
                .query((row,n) -> new RefundScope(row.getObject(1, UUID.class), row.getString(2), row.getLong(3),
                        row.getLong(4), row.getObject(5, UUID.class))).optional().orElseThrow(OrderingProblem::missing);
        UUID session = refund.session();
        String role = actor == null ? "MANAGER" : actor.staffRole();
        if ("WAITER".equals(role)) StaffDuty.requireWaiter(jdbc, actor.staffId(), actor.restaurantId(), session);
        String name = actor == null ? manager : jdbc.sql("SELECT username FROM staff_account WHERE id=:staff")
                .param("staff", actor.staffId()).query(String.class).single();
        if ("MPESA".equals(refund.method()) && (!confirmed || reason == null || reason.isBlank())) {
            throw bad("Confirm that cash was handed over and record a reason.");
        }
        if (jdbc.sql("SELECT returned_at IS NOT NULL FROM takeaway_refund WHERE item_id=:id")
                .param("id", item).query(Boolean.class).single()) {
            throw conflict("REFUND_ALREADY_RETURNED", "This cash refund was already recorded.");
        }
        long alreadyReturned = jdbc.sql("""
                SELECT coalesce(sum(amount_minor),0) FROM takeaway_refund WHERE payment_id=:payment AND returned_at IS NOT NULL
                """).param("payment", refund.payment()).query(Long.class).single();
        // Refund only the original item amounts. M-Pesa rounding stays on the immutable charge.
        if (alreadyReturned > refund.bill() || refund.amount() > refund.bill() - alreadyReturned) {
            throw conflict("REFUND_LIMIT_EXCEEDED", "The payout would exceed the original bill.");
        }
        int updated = jdbc.sql("""
                UPDATE takeaway_refund SET returned_at=now(),returned_by=:staff,returned_name=:name,returned_role=:role,
                    return_reason=:reason
                WHERE item_id=:item AND returned_at IS NULL
                """).param("item", item).param("staff", actor == null ? null : actor.staffId())
                .param("name", name).param("role", role).param("reason", reason).update();
        if (updated == 0) throw conflict("REFUND_ALREADY_RETURNED", "This cash refund was already recorded.");
        Payments.autoClose(jdbc, session);
        return jdbc.sql("SELECT amount_minor,returned_at FROM takeaway_refund WHERE item_id=:item")
                .param("item", item).query((row, n) -> object().put("itemId", item.toString())
                        .put("amountMinor", row.getLong(1)).put("returnedAt", row.getString(2))).single();
    }

    static void verifyCollection(JdbcClient jdbc, UUID order, String proof) {
        var credentials = jdbc.sql("""
                SELECT c.pin_hash,c.recovery_hash,(c.collection_retry_after>now()) AS locked
                FROM takeaway_checkout c JOIN payment_attempt p ON p.id=c.payment_id
                WHERE c.accepted_order_id=:id AND p.status='SUCCEEDED'
                FOR UPDATE OF c
                """).param("id", order).query((row, n) -> new Pickup(row.getString(1), row.getString(2),
                        row.getBoolean(3))).optional().orElseThrow(OrderingProblem::missing);
        if (credentials.locked()) throw new PickupRejected(true);
        if (proof == null || proof.isBlank()) throw conflict("PICKUP_PROOF_REQUIRED", "Enter the private pickup PIN or receipt proof.");
        boolean pin = proof.matches("[0-9]{6}");
        String hash = pin ? credentials.pin() : credentials.receipt();
        if (proof.length() <= 32 && PROOF_HASH.matches(proof, hash)) {
            jdbc.sql("UPDATE takeaway_checkout SET collection_evidence=:method WHERE accepted_order_id=:id")
                    .param("id", order).param("method", pin ? "PIN" : "RECEIPT_PROOF").update();
            return;
        }
        jdbc.sql("""
                UPDATE takeaway_checkout SET failed_collection_attempts=failed_collection_attempts+1,
                    collection_retry_after=now()+make_interval(secs=>least(300, (failed_collection_attempts+1)*5))
                WHERE accepted_order_id=:id
                """).param("id", order).update();
        throw new PickupRejected(false);
    }

    private record Pickup(String pin, String receipt, boolean locked) {}

    static final class PickupRejected extends RuntimeException {
        private final boolean locked;
        PickupRejected(boolean locked) { this.locked = locked; }
        OrderingProblem problem() {
            return locked ? new OrderingProblem(429, "PICKUP_RETRY_LATER", "Wait before trying again.")
                    : new OrderingProblem(422, "PICKUP_PROOF_INVALID", "The pickup credentials did not match.");
        }
    }

    private static byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    private static byte[] encrypt(String secret, String bearer, UUID session) {
        byte[] nonce = randomBytes(12);
        byte[] encrypted = crypt(Cipher.ENCRYPT_MODE, secret.getBytes(StandardCharsets.UTF_8), nonce, bearer, session);
        return ByteBuffer.allocate(nonce.length + encrypted.length).put(nonce).put(encrypted).array();
    }

    private static String decrypt(byte[] encrypted, String bearer, UUID session) {
        var buffer = ByteBuffer.wrap(encrypted);
        byte[] nonce = new byte[12];
        buffer.get(nonce);
        byte[] payload = new byte[buffer.remaining()];
        buffer.get(payload);
        return new String(crypt(Cipher.DECRYPT_MODE, payload, nonce, bearer, session), StandardCharsets.UTF_8);
    }

    private static byte[] crypt(int mode, byte[] payload, byte[] nonce, String bearer, UUID session) {
        try {
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            var key = digest("rose-roots/takeaway-pickup/v1:" + bearer);
            cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
            cipher.updateAAD(session.toString().getBytes(StandardCharsets.UTF_8));
            return cipher.doFinal(payload);
        } catch (GeneralSecurityException invalid) {
            throw missing();
        }
    }
}