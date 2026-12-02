package com.roseroots.server.ordering;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static com.roseroots.server.ordering.OrderingJson.*;
import static com.roseroots.server.ordering.OrderingProblem.conflict;
import static com.roseroots.server.ordering.OrderingProblem.missing;
import static com.roseroots.server.ordering.OrderingSecurity.Actor;

@Service
@Profile("catalog")
class OrderingService {
    record Result(int status, JsonNode body) {}

    private record Device(UUID id, UUID tableId, String tableNumber, long version) {}
    record Session(UUID id, String mode, UUID tableId, String tableNumber, String pickup, String status,
                           Instant createdAt, Instant expiresAt, Instant closedAt, boolean paymentFirst) {
        String currentStatus(Instant now) {
            return status.equals("OPEN") && !expiresAt.isAfter(now) ? "EXPIRED" : status;
        }

        void requireOpen(Instant now) {
            switch (currentStatus(now)) {
                case "EXPIRED" -> throw conflict("SESSION_EXPIRED", "The dining session expired.");
                case "CLOSED" -> throw conflict("SESSION_CLOSED", "The dining session is closed.");
                default -> { }
            }
        }
    }

    private record Quote(Instant expiresAt, JsonNode draft, JsonNode pricing) {}
    private record Submission(byte[] fingerprint, JsonNode response) {}
    record Cursor(long after, long through) {}

    private final JdbcClient jdbc;
    private final OrderingPricing pricing;

    OrderingService(JdbcClient jdbc, OrderingPricing pricing) {
        this.jdbc = jdbc;
        this.pricing = pricing;
    }

    ObjectNode device(Actor actor) {
        Device device = device(actor, false);
        return object().put("id", device.id().toString()).put("version", device.version())
                .set("table", table(device.tableId(), device.tableNumber()));
    }

    @Transactional
    public Result start(Actor actor, String mode, boolean resumeCompletion) {
        Device device = device(actor, true);
        Instant now = now();
        var existing = resumableVisit(device.id());
        while (existing.isPresent() && Payments.autoClose(jdbc, existing.get().id())) {
            existing = resumableVisit(device.id());
        }
        if (resumeCompletion && existing.isEmpty()) {
            var recent = jdbc.sql("""
                    SELECT * FROM dining_session WHERE terminal_id=:terminal AND terminal_released_at IS NULL
                    ORDER BY created_at DESC, id DESC LIMIT 1
                    """).param("terminal", device.id()).query(OrderingService::sessionRow).optional();
            if (recent.isPresent() && Payments.receiptPending(jdbc, recent.get().id())) {
                var session = recent.get();
                if (!session.mode().equals(mode)) throw conflict("SESSION_MODE_CONFLICT",
                        "Finish the previous visit before changing service mode.");
                return new Result(200, sessionJson(session, now));
            }
        }
        if (existing.isPresent()) {
            var session = existing.get();
            boolean expired = session.currentStatus(now).equals("EXPIRED");
            boolean sameMode = session.mode().equals(mode);
            if (sameMode && !expired) return new Result(200, sessionJson(session, now));
            boolean hasWork = jdbc.sql("""
                    SELECT EXISTS(SELECT 1 FROM accepted_order WHERE session_id=:id)
                        OR EXISTS(SELECT 1 FROM payment_attempt WHERE session_id=:id)
                        OR EXISTS(SELECT 1 FROM assistance_request WHERE session_id=:id AND status <> 'COMPLETED')
                    """).param("id", session.id()).query(Boolean.class).single();
            if (hasWork && sameMode) return new Result(200, sessionJson(session, now));
            if (hasWork) throw conflict("SESSION_MODE_CONFLICT",
                    "Ask a Manager to help finish this visit before starting another.");
            if (expired) {
                jdbc.sql("UPDATE dining_session SET status='EXPIRED' WHERE id=:id")
                        .param("id", session.id()).update();
            } else {
                Payments.recordClosure(jdbc, session.id(), null, actor.credentialId());
            }
        }
        UUID id = UUID.randomUUID();
        boolean dineIn = mode.equals("DINE_IN");
        if (dineIn && (device.tableId() == null || !jdbc.sql("SELECT enabled FROM ordering_table WHERE id=:id FOR SHARE")
                .param("id", device.tableId()).query(Boolean.class).optional().orElse(false))) {
            throw conflict("DEVICE_UNASSIGNED", "This terminal has no authorized table assignment.");
        }
        var session = new Session(id, mode, dineIn ? device.tableId() : null, dineIn ? device.tableNumber() : null,
                dineIn ? null : "P-" + String.format(java.util.Locale.ROOT, "%03d",
                        jdbc.sql("SELECT nextval('takeaway_pickup_number')").query(Long.class).single()), "OPEN", now, now.plus(8, ChronoUnit.HOURS), null, !dineIn);
        jdbc.sql("""
                INSERT INTO dining_session (id, restaurant_id, terminal_id, mode, table_id, table_number,
                    pickup_reference, created_at, expires_at, status, takeaway_payment_first)
                VALUES (:id, :restaurant, :terminal, :mode, :table, :number, :pickup, :created, :expires, 'OPEN', :mode='TAKEAWAY')
                """).param("id", id).param("restaurant", actor.restaurantId()).param("terminal", device.id())
                .param("mode", mode).param("table", session.tableId()).param("number", session.tableNumber())
                .param("pickup", session.pickup()).param("created", utc(session.createdAt()))
                .param("expires", utc(session.expiresAt())).update();
        return new Result(201, sessionJson(session, now));
    }

    private java.util.Optional<Session> resumableVisit(UUID terminal) {
        return jdbc.sql("""
                SELECT s.* FROM dining_session s WHERE terminal_id = :terminal AND terminal_released_at IS NULL AND
                    (status = 'OPEN' OR status = 'EXPIRED' AND
                        EXISTS(SELECT 1 FROM accepted_order WHERE session_id = s.id))
                ORDER BY created_at, id LIMIT 1 FOR UPDATE OF s
                """)
                .param("terminal", terminal).query(OrderingService::sessionRow).optional();
    }

    ObjectNode session(Actor actor, UUID id) { return sessionJson(ownedSession(actor, id, false), now()); }

    @Transactional
    public ObjectNode quote(Actor actor, ObjectNode draft) {
        UUID sessionId = id(draft, "sessionId");
        var session = ownedSession(actor, sessionId, true);
        session.requireOpen(now());
        ObjectNode snapshot = pricing.price(draft, session.mode()).snapshot();
        Instant now = now();
        session.requireOpen(now);
        UUID quoteId = UUID.randomUUID();
        Instant expires = now.plus(5, ChronoUnit.MINUTES);
        jdbc.sql("""
                INSERT INTO ordering_quote (id, session_id, expires_at, draft, pricing)
                VALUES (:id, :session, :expires, CAST(:draft AS jsonb), CAST(:pricing AS jsonb))
                """).param("id", quoteId).param("session", sessionId).param("expires", utc(expires))
                .param("draft", draft.toString()).param("pricing", snapshot.toString()).update();
        return snapshot.put("quoteId", quoteId.toString()).put("sessionId", sessionId.toString())
                .put("expiresAt", expires.toString());
    }

    @Transactional
    public Result submit(Actor actor, UUID key, JsonNode body) {
        UUID sessionId = id(body, "sessionId");
        ownedSession(actor, sessionId, false);
        byte[] fingerprint = digest(canonical(body).toString());
        UUID quoteId = id(body, "quoteId");
        boolean locked = jdbc.sql("SELECT pg_try_advisory_xact_lock(hashtextextended(:scope, 0))")
                .param("scope", sessionId + "/" + key).query(Boolean.class).single();
        if (!locked) {
            throw conflict("IDEMPOTENCY_IN_PROGRESS", "This submission is still being committed.");
        }
        var previous = jdbc.sql("""
                SELECT sub.request_fingerprint, sub.accepted_response, o.sequence FROM ordering_submission sub
                JOIN accepted_order o ON o.id=sub.order_id
                WHERE sub.session_id = :session AND sub.idempotency_key = :key
                """).param("session", sessionId).param("key", key)
                .query((row, index) -> new Submission(row.getBytes(1), ((ObjectNode) parse(row.getString(2))).put("orderNumber", "#" + row.getLong(3)))).optional();
        if (previous.isPresent()) {
            if (!MessageDigest.isEqual(previous.get().fingerprint(), fingerprint)) {
                throw conflict("IDEMPOTENCY_CONFLICT", "This key has already accepted a different request.");
            }
            return new Result(200, previous.get().response());
        }
        var session = ownedSession(actor, sessionId, true);
        session.requireOpen(now());
        if (TakeawayCheckout.required(jdbc, sessionId)) {
            throw conflict("TAKEAWAY_PAYMENT_REQUIRED", "Complete the Takeaway cash checkout before sending the order.");
        }
        Payments.requireMutable(jdbc, sessionId);
        return acceptValidated(actor, key, fingerprint, session, quoteId, validateCheckout(session, body, false), false);
    }

    record ValidatedDraft(ObjectNode draft, OrderingPricing.Price price, Instant quoteExpiry) {}

    ValidatedDraft validateCheckout(Session session, JsonNode body, boolean captured) {
        UUID sessionId = session.id();
        UUID quoteId = id(body, "quoteId");
        if (!body.path("allergyReviewed").isBoolean()) {
            throw OrderingProblem.bad("Expected a boolean allergyReviewed field.");
        }
        if (!body.path("allergyReviewed").booleanValue()) {
            throw new OrderingProblem(422, "REVIEW_REQUIRED", "Confirm allergy review before submitting.");
        }
        ObjectNode draft = OrderingPricing.draft(body);
        if (draft.path("visitAllergy").path("kind").asText().equals("UNREVIEWED")) {
            throw new OrderingProblem(422, "REVIEW_REQUIRED", "Review the visit allergy declaration.");
        }
        Quote quote = jdbc.sql("""
                SELECT expires_at, draft, pricing FROM ordering_quote
                WHERE id = :id AND session_id = :session
                AND NOT EXISTS (SELECT 1 FROM accepted_order WHERE quote_id = :id)
                """).param("id", quoteId).param("session", sessionId)
                .query((row, index) -> new Quote(instant(row, "expires_at"), parse(row.getString("draft")),
                        parse(row.getString("pricing")))).optional().orElseThrow(OrderingService::unusableQuote);
        if (!captured && !quote.expiresAt().isAfter(now())) {
            throw unusableQuote();
        }
        if (!quote.draft().equals(draft)) {
            throw new OrderingProblem(422, "INVALID_SELECTION", "The order differs from its reviewed quote.");
        }
        var runningBill = jdbc.sql("""
                SELECT count(*) AS rounds, COALESCE(sum(payable_minor), 0) AS subtotal
                FROM accepted_order WHERE session_id = :session
                """).param("session", sessionId)
                .query((row, index) -> new RunningBill(row.getInt("rounds"), row.getLong("subtotal"))).single();
        if (runningBill.rounds() >= 200) {
            throw new OrderingProblem(422, "INVALID_SELECTION", "The session has reached the supported number of orders.");
        }
        OrderingPricing.Price current = pricing.price(draft, session.mode());
        OrderingPricing.amount(runningBill.subtotal() + current.subtotal());
        if (!canonical(quote.pricing()).toString().equals(canonical(current.snapshot()).toString())) {
            throw conflict("PRICE_CHANGED", "The catalog pricing or customization snapshot changed. Request a new quote.");
        }
        return new ValidatedDraft(draft, current, quote.expiresAt());
    }

    Result acceptCapturedTakeaway(Actor terminal, UUID payment, JsonNode body) {
        var session = ownedSession(terminal, id(body, "sessionId"), true);
        if (!"TAKEAWAY".equals(session.mode())) throw OrderingProblem.missing();
        return acceptValidated(terminal, payment, digest(canonical(body).toString()), session,
                id(body, "quoteId"), validateCheckout(session, body, true), true);
    }

    private Result acceptValidated(Actor actor, UUID key, byte[] fingerprint, Session session, UUID quoteId,
                                   ValidatedDraft validated, boolean captured) {
        UUID sessionId = session.id();
        var draft = validated.draft();
        var current = validated.price();
        Instant acceptedAt = now();
        if (!captured) session.requireOpen(acceptedAt);
        if (!captured && !validated.quoteExpiry().isAfter(acceptedAt)) {
            throw unusableQuote();
        }
        UUID orderId = UUID.randomUUID();
        var profiles = PreparationProfiles.load(jdbc, current.lines());
        var delay = current.lines().stream().anyMatch(line -> !profiles.containsKey(line.menuItemId())) ? null
                : utc(acceptedAt.plusSeconds(profiles.values().stream().mapToInt(PreparationProfiles.Profile::lower).max().orElseThrow()));
        jdbc.sql("""
                INSERT INTO accepted_order
                    (id, session_id, quote_id, accepted_at, status, visit_allergy, subtotal_minor, payable_minor, delay_at)
                VALUES (:id, :session, :quote, :accepted, 'RECEIVED', CAST(:allergy AS jsonb), :subtotal, :subtotal, :delay)
                """).param("id", orderId).param("session", sessionId).param("quote", quoteId)
                .param("accepted", utc(acceptedAt)).param("allergy", draft.get("visitAllergy").toString())
                .param("subtotal", current.subtotal()).param("delay", delay)
                .update();
        int position = 0;
        for (var line : current.lines()) {
            var profile = profiles.get(line.menuItemId());
            var workload = profile == null ? null : profile.workload(line);
            jdbc.sql("""
                    INSERT INTO accepted_order_item (id, order_id, menu_item_id, position, pricing, allergy,
                        instructions, allergy_risk, allergy_review_status, preparation_status, station_id, planned_duration_seconds,
                        estimated_lower_seconds, estimated_upper_seconds)
                    VALUES (:id, :order, :menu, :position, CAST(:pricing AS jsonb), CAST(:allergy AS jsonb),
                        :instructions, CAST(:risk AS jsonb), :review, 'RECEIVED', :station, :duration, :lower, :upper)
                    """).param("id", UUID.randomUUID()).param("order", orderId).param("menu", line.menuItemId())
                    .param("position", position++).param("pricing", line.pricing().toString())
                    .param("allergy", line.allergy().toString()).param("instructions", line.instructions())
                    .param("station", profile == null ? null : profile.station())
                    .param("duration", profile == null ? null : profile.lower())
                    .param("lower", workload == null ? null : workload.lower()).param("upper", workload == null ? null : workload.upper())
                    .param("risk", line.risk().toString()).param("review", line.risk().path("unresolved").booleanValue()
                            ? "PENDING_ALLERGY_REVIEW" : "NOT_REQUIRED").update();
        }
        ObjectNode accepted = ownedOrder(actor, orderId).order();
        jdbc.sql("""
                INSERT INTO ordering_submission
                    (session_id, idempotency_key, request_fingerprint, order_id, accepted_response)
                VALUES (:session, :key, :fingerprint, :order, CAST(:response AS jsonb))
                """).param("session", sessionId).param("key", key).param("fingerprint", fingerprint)
                .param("order", orderId).param("response", accepted.toString()).update();
        outbox(orderId, 1, "ORDER_CREATED", acceptedAt);
        Payments.advanceBill(jdbc, sessionId);
        return new Result(201, accepted);
    }

    private record RunningBill(int rounds, long subtotal) {}

    ObjectNode order(Actor actor, UUID orderId) { return ownedOrder(actor, orderId).order(); }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ObjectNode history(Actor actor, UUID sessionId, String cursor, int limit) {
        ownedSession(actor, sessionId, false);
        requireCurrentHistory(sessionId);
        return page(null, sessionId, cursor, limit, false);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ObjectNode kitchen(Actor actor, String cursor, int limit) {
        return page(actor.restaurantId(), null, cursor, limit, false, actor);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ObjectNode kitchenHistory(Actor actor, String cursor, int limit) {
        return page(actor.restaurantId(), null, cursor, limit, true, actor);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ObjectNode managerKitchen(String cursor) {
        UUID restaurant = jdbc.sql("SELECT id FROM ordering_restaurant").query(UUID.class).optional()
                .orElseThrow(OrderingProblem::missing);
        var page = page(restaurant, null, cursor, 50, false);
        var progress = new java.util.LinkedHashMap<UUID, ArrayNode>();
        for (var ticket : page.withArray("tickets")) {
            var id = UUID.fromString(ticket.at("/order/id").asText());
            progress.put(id, ((ObjectNode) ticket).putArray("chefProgress"));
        }
        if (!progress.isEmpty()) {
            jdbc.sql("""
                    SELECT i.order_id,i.id,a.username,work.state,sum(work.units)::int AS units
                    FROM accepted_order_item i
                    JOIN LATERAL (
                        SELECT chef_id AS chef, status AS state, quantity AS units FROM order_item_allocation
                        WHERE item_id=i.id AND status<>'RELEASED'
                        UNION ALL
                        SELECT i.claimed_by,i.preparation_status,(i.pricing->>'quantity')::int
                        WHERE i.claimed_by IS NOT NULL AND i.preparation_status<>'CANCELLED'
                    ) work ON true
                    JOIN staff_account a ON a.id=work.chef
                    WHERE i.order_id IN (:orders)
                    GROUP BY i.order_id,i.id,a.username,work.state ORDER BY i.order_id,i.id,a.username,work.state
                    """).param("orders", java.util.List.copyOf(progress.keySet())).query((r, index) -> {
                        progress.get(r.getObject(1, UUID.class)).add(object().put("itemId",r.getString(2))
                                .put("chef",r.getString(3)).put("status",r.getString(4)).put("quantity",r.getInt(5)));
                        return true;
                    }).list();
        }
        return page;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ObjectNode bill(Actor actor, UUID sessionId) {
        ownedSession(actor, sessionId, false);
        requireCurrentHistory(sessionId);
        var orders = jdbc.sql("""
                SELECT id, payable_minor FROM accepted_order WHERE session_id = :id ORDER BY sequence
                """).param("id", sessionId).<ObjectNode>query((row, index) -> object().put("orderId", row.getString("id"))
                        .set("totals", OrderingPricing.totals(row.getLong("payable_minor")))).list();
        long subtotal = 0;
        ArrayNode list = array();
        for (JsonNode order : orders) {
            subtotal = OrderingPricing.amount(subtotal + order.path("totals").path("subtotalMinor").longValue());
            list.add(order);
        }
        ObjectNode result = object().put("sessionId", sessionId.toString()).put("asOf", now().toString());
        result.set("orders", list);
        result.set("totals", OrderingPricing.totals(subtotal));
        return result;
    }

    private record CustomerItem(UUID order, ItemState item, ObjectNode previous, long orderVersion, long billVersion) {}

    @Transactional
    public ObjectNode previewItem(Actor actor, UUID session, UUID order, UUID item, long itemVersion,
                                  long orderVersion, JsonNode replacement) {
        var visit = ownedSession(actor, session, true);
        var current = customerItem(actor, session, order, item, itemVersion, orderVersion);
        visit.requireOpen(now());
        Payments.requireMutable(jdbc, session);
        return itemPreview(session, visit.mode(), item, current, replacement).response();
    }

    @Transactional
    public ObjectNode changeCustomerItem(Actor actor, UUID session, UUID order, UUID item, UUID key,
            long itemVersion, long orderVersion, JsonNode replacement, String reviewedFingerprint) {
        var visit = ownedSession(actor, session, true);
        byte[] fingerprint = digest(canonical(object().put("order", order.toString()).put("item", item.toString())
                .put("itemVersion", itemVersion).put("orderVersion", orderVersion)
                .put("reviewedFingerprint", reviewedFingerprint).set("replacement", replacement)).toString());
        var replay = jdbc.sql("""
                SELECT fingerprint,result::text FROM accepted_item_change WHERE session_id=:session AND idempotency_key=:key
                """).param("session", session).param("key", key).query((row, index) -> {
                    if (!java.security.MessageDigest.isEqual(fingerprint, row.getBytes(1))) {
                        throw conflict("IDEMPOTENCY_CONFLICT", "The key was already used for a different item change.");
                    }
                    return (ObjectNode) parse(row.getString(2));
                }).optional();
        if (replay.isPresent()) return replay.get();
        var current = customerItem(actor, session, order, item, itemVersion, orderVersion);
        visit.requireOpen(now());
        Payments.requireMutable(jdbc, session);
        var time = now();
        boolean cancel = replacement == null;
        if (cancel) {
            jdbc.sql("""
                    UPDATE accepted_order_item SET preparation_status='CANCELLED',customer_cancelled=true,claimed_by=NULL,
                        version=version+1,updated_by=:actor WHERE id=:id
                    """).param("actor", actor.credentialId()).param("id", item).update();
        } else {
            var preview = itemPreview(session, visit.mode(), item, current, replacement);
            if (!preview.response().path("fingerprint").asText().equals(reviewedFingerprint)) {
                throw conflict("PRICE_CHANGED", "The item or bill changed. Review a new preview before saving.");
            }
            var line = preview.line();
            var profile = preview.profile();
            var work = profile.workload(line);
            jdbc.sql("""
                    UPDATE accepted_order_item SET menu_item_id=:menu, pricing=CAST(:pricing AS jsonb),
                        instructions=:instructions, allergy_risk=CAST(:risk AS jsonb),
                        allergy_review_status=:review, station_id=:station, planned_duration_seconds=:duration,
                        estimated_lower_seconds=:lower,estimated_upper_seconds=:upper,
                        claimed_by=NULL,version=version+1,updated_by=:actor WHERE id=:id
                    """).param("menu", line.menuItemId()).param("pricing", line.pricing().toString())
                    .param("instructions", line.instructions()).param("risk", line.risk().toString())
                    .param("review", line.risk().path("unresolved").booleanValue()
                            ? "PENDING_ALLERGY_REVIEW" : "NOT_REQUIRED")
                    .param("station", profile.station()).param("duration", profile.lower())
                    .param("lower", work == null ? null : work.lower()).param("upper", work == null ? null : work.upper())
                    .param("actor", actor.credentialId()).param("id", item).update();
        }
        releaseUnstartedAllocations(actor, item, itemVersion+1, cancel ? "Customer cancellation" : "Customer edit", time);
        if (current.item().chef() != null) {
            preparationEvent(actor, item, order, current.item(), "RELEASED", null,
                    cancel ? "CANCELLED" : "RECEIVED", cancel ? "Customer cancellation" : "Customer edit", time);
        }
        jdbc.sql("""
                UPDATE accepted_order SET delay_at=(
                    SELECT CASE WHEN count(*)=count(planned_duration_seconds)
                        THEN accepted_at + make_interval(secs=>max(planned_duration_seconds)) END
                    FROM accepted_order_item WHERE order_id=:order AND preparation_status<>'CANCELLED')
                WHERE id=:order
                """).param("order", order).update();
        long nextOrder = updateOrder(order, time);
        Payments.advanceBill(jdbc, session);
        var result = object().put("itemId", item.toString()).put("orderId", order.toString())
                .put("itemVersion", itemVersion+1).put("orderVersion", nextOrder).put("billVersion", current.billVersion()+1);
        var after = itemSnapshot(item);
        jdbc.sql("""
                INSERT INTO accepted_item_change(session_id,order_id,item_id,idempotency_key,fingerprint,
                    terminal_credential_id,action,before_snapshot,after_snapshot,result)
                VALUES (:session,:order,:item,:key,:fingerprint,:actor,:action,
                    CAST(:before AS jsonb),CAST(:after AS jsonb),CAST(:result AS jsonb))
                """).param("session", session).param("order", order).param("item", item).param("key", key)
                .param("fingerprint", fingerprint).param("actor", actor.credentialId())
                .param("action", cancel ? "CANCEL" : "EDIT").param("before", current.previous().toString())
                .param("after", after.toString()).param("result", result.toString()).update();
        return result;
    }

    // Called with the visit locked by resetOwned, as for individual Customer changes.
    void cancelUnstartedVisitItems(Actor actor, UUID session) {
        record Line(UUID order, UUID item, long version) {}
        var lines = jdbc.sql("""
                SELECT o.id,i.id,i.version FROM accepted_order o JOIN accepted_order_item i ON i.order_id=o.id
                WHERE o.session_id=:session AND i.preparation_status='RECEIVED' ORDER BY o.id,i.id
                """).param("session", session).query((row, index) -> new Line(
                        row.getObject(1, UUID.class), row.getObject(2, UUID.class), row.getLong(3))).list();
        for (var line : lines) {
            long orderVersion = jdbc.sql("SELECT version FROM accepted_order WHERE id=:id")
                    .param("id", line.order()).query(Long.class).single();
            changeCustomerItem(actor, session, line.order(), line.item(), UUID.randomUUID(),
                    line.version(), orderVersion, null, null);
        }
    }

    private CustomerItem customerItem(Actor actor, UUID session, UUID order, UUID item, long version, long orderVersion) {
        var versions = jdbc.sql("""
                SELECT o.version,s.bill_version FROM accepted_order o JOIN dining_session s ON s.id=o.session_id
                JOIN accepted_order_item i ON i.order_id=o.id
                WHERE s.id=:session AND o.id=:order AND i.id=:item AND s.restaurant_id=:restaurant FOR UPDATE OF o
                """).param("session", session).param("order", order).param("item", item).param("restaurant", actor.restaurantId())
                .query((row, index) -> new long[]{row.getLong(1),row.getLong(2)}).optional().orElseThrow(OrderingProblem::missing);
        var before = itemSnapshot(item);
        if (!"RECEIVED".equals(before.path("preparation_status").asText())) {
            throw conflict("ITEM_PREPARATION_STARTED", "This item is no longer awaiting preparation.");
        }
        var state = itemAtVersion(item, version);
        if (versions[0] != orderVersion) throw conflict("VERSION_CONFLICT", "The order changed. Reload it.");
        return new CustomerItem(order, state, before, versions[0], versions[1]);
    }

    private ObjectNode itemSnapshot(UUID item) {
        return (ObjectNode) jdbc.sql("SELECT to_jsonb(i)::text FROM accepted_order_item i WHERE id=:id")
                .param("id", item).query(String.class).optional().map(OrderingJson::parse).orElseThrow(OrderingProblem::missing);
    }

    private record ItemPreview(OrderingPricing.Line line, PreparationProfiles.Profile profile, ObjectNode response) {}

    private ItemPreview itemPreview(UUID session, String mode, UUID item, CustomerItem current, JsonNode replacement) {
        var line = object().put("clientLineId", current.previous().path("pricing").path("clientLineId").asText());
        line.setAll((ObjectNode) fields(replacement, "menuItemId", "quantity", "selections", "preparationInstructions"));
        int packaged = Math.min(current.previous().path("pricing").path("packagedQuantity").asInt(),
                (int) integer(line, "quantity", 1, 99));
        if (packaged > 0) line.put("packagedQuantity", packaged);
        line.set("allergy", current.previous().get("allergy"));
        var draft = object().put("sessionId", session.toString());
        draft.set("visitAllergy", jdbc.sql("SELECT visit_allergy::text FROM accepted_order WHERE id=:id")
                .param("id", current.order()).query(String.class).optional().map(OrderingJson::parse).orElseThrow());
        draft.putArray("lines").add(line);
        var priced = pricing.price(draft, mode);
        var result = priced.lines().getFirst();
        long payable = jdbc.sql("SELECT COALESCE(sum(payable_minor),0) FROM accepted_order WHERE session_id=:session")
                .param("session", session).query(Long.class).single();
        OrderingPricing.amount(payable - current.previous().path("pricing").path("extendedMinor").asLong() + priced.subtotal());
        var profile = PreparationProfiles.load(jdbc, priced.lines()).get(result.menuItemId());
        if (profile == null || jdbc.sql("SELECT id FROM kitchen_station WHERE id=:id AND active FOR SHARE")
                .param("id", profile.station()).query(UUID.class).optional().isEmpty()) {
            throw conflict("PREPARATION_UNAVAILABLE", "This dish has no active preparation configuration.");
        }
        var workload = profile.workload(result);
        var fingerprint = object().put("item",item.toString()).put("version",current.item().version())
                .put("orderVersion",current.orderVersion()).put("billVersion",current.billVersion())
                .put("station",profile.station().toString()).put("baseDuration",profile.lower());
        if (workload != null) fingerprint.put("lower", workload.lower()).put("upper", workload.upper());
        var paymentHistory = jdbc.sql("""
                SELECT COALESCE(jsonb_agg(jsonb_build_array(id,version,status) ORDER BY id),'[]'::jsonb)::text
                FROM payment_attempt WHERE session_id=:session
                """).param("session", session).query(String.class).single();
        fingerprint.set("paymentHistory", parse(paymentHistory));
        fingerprint.set("proposal",line);
        fingerprint.set("pricing",result.pricing());
        fingerprint.set("allergyRisk",result.risk());
        var response = object().put("fingerprint", java.util.HexFormat.of().formatHex(digest(canonical(fingerprint).toString())));
        response.set("pricing",result.pricing());
        return new ItemPreview(result, profile, response);
    }

    private record Allocation(UUID id, UUID chef, int quantity, String status, long version) {}

    @Transactional
    public ObjectNode allocate(Actor actor, UUID itemId, int quantity, long version) {
        requirePersonalChef(actor);
        UUID order = lockItemOrder(actor, itemId);
        var item = itemAtVersion(itemId, version);
        requireAllocatable(item);
        requireStation(actor.restaurantId(), actor.staffId(), item.station());
        int available = purchasedQuantity(itemId) - allocatedQuantity(itemId);
        if (quantity < 1 || quantity > available) {
            throw conflict("QUANTITY_UNAVAILABLE", "Fewer units are available. Reload the ticket.");
        }
        var allocation = new Allocation(UUID.randomUUID(), actor.staffId(), quantity, "CLAIMED", 1);
        jdbc.sql("""
                INSERT INTO order_item_allocation (id,item_id,chef_id,quantity,status,version)
                VALUES (:id,:item,:chef,:quantity,'CLAIMED',1)
                """).param("id", allocation.id()).param("item", itemId).param("chef", allocation.chef())
                .param("quantity", quantity).update();
        Instant time = now();
        allocationEvent(actor, allocation, version+1, "CLAIMED", null, allocation.chef(), null, time);
        return refreshAllocatedItem(actor, order, itemId, time);
    }

    @Transactional
    public ObjectNode changeAllocation(Actor actor, UUID itemId, UUID allocationId, String action, UUID target,
                                       String reason, long version) {
        boolean reassignment = action.equals("REASSIGNED");
        if (reassignment) {
            if (!actor.personalSession() || !actor.prioritySupervisor()) throw preparationForbidden();
        } else {
            requirePersonalChef(actor);
        }
        UUID order = lockItemOrder(actor, itemId);
        long itemVersion = jdbc.sql("SELECT version FROM accepted_order_item WHERE id=:id")
                .param("id", itemId).query(Long.class).single();
        var item = itemAtVersion(itemId, itemVersion);
        requireAllocatable(item);
        var before = allocations(itemId).stream().filter(allocation -> allocation.id().equals(allocationId))
                .findFirst().orElseThrow(OrderingProblem::missing);
        if (before.version() != version) {
            throw conflict("VERSION_CONFLICT", "The allocation changed. Reload the ticket.");
        }
        if (!reassignment && !before.chef().equals(actor.staffId())) throw preparationForbidden();
        String next = switch (action) {
            case "STARTED" -> allocationTransition(before, "CLAIMED", "PREPARING");
            case "READY" -> allocationTransition(before, "PREPARING", "READY");
            case "RELEASED" -> allocationTransition(before, "CLAIMED", "RELEASED");
            case "REASSIGNED" -> {
                if (before.chef().equals(target) || !(before.status().equals("CLAIMED") || before.status().equals("PREPARING"))) {
                    throw conflict("INVALID_TRANSITION", "Choose a different Chef for unfinished work.");
                }
                yield before.status();
            }
            default -> throw new IllegalArgumentException("Unknown allocation action");
        };
        UUID chef = reassignment ? target : before.chef();
        if (!next.equals("RELEASED")) requireStation(actor.restaurantId(), chef, item.station());
        Instant time = now();
        jdbc.sql("""
                UPDATE order_item_allocation SET chef_id=:chef,status=:status,version=version+1,
                    started_at=CASE WHEN :action='STARTED' THEN :time ELSE started_at END WHERE id=:id
                """).param("chef", chef).param("status", next).param("action", action)
                .param("time", utc(time)).param("id", allocationId).update();
        allocationEvent(actor, new Allocation(allocationId, chef, before.quantity(), next, version+1),
                itemVersion+1, action, before.chef(), next.equals("RELEASED") ? null : chef, reason, time);
        return refreshAllocatedItem(actor, order, itemId, time);
    }

    @Transactional(readOnly = true)
    public ObjectNode readAllocations(Actor actor, UUID itemId) {
        if (!actor.personalSession() || !actor.prioritySupervisor()) requirePersonalChef(actor);
        jdbc.sql("""
                SELECT i.id FROM accepted_order_item i JOIN accepted_order o ON o.id=i.order_id
                JOIN dining_session s ON s.id=o.session_id WHERE i.id=:id AND s.restaurant_id=:restaurant
                """).param("id", itemId).param("restaurant", actor.restaurantId()).query(UUID.class).optional()
                .orElseThrow(OrderingProblem::missing);
        var result = object();
        var rows = result.putArray("allocations");
        jdbc.sql("""
                SELECT a.id,a.chef_id,a.quantity,a.status,a.version,s.username,
                    s.enabled AND NOT s.password_reset_required AND coalesce(s.available_until>now(),false)
                    AND c.revoked_at IS NULL AND c.expires_at>now() AS on_duty
                FROM order_item_allocation a JOIN staff_account s ON s.id=a.chef_id
                JOIN ordering_credential c ON c.id=s.credential_id
                WHERE a.item_id=:item AND (:supervisor OR a.chef_id=:chef)
                ORDER BY s.username,a.id
                """).param("item", itemId).param("supervisor", actor.prioritySupervisor()).param("chef", actor.staffId())
                .query((row, index) -> object().put("id", row.getString("id")).put("chefId", row.getString("chef_id"))
                        .put("chefName", row.getString("username")).put("onDuty", row.getBoolean("on_duty"))
                        .put("quantity", row.getInt("quantity")).put("status", row.getString("status"))
                        .put("version", row.getLong("version"))).list().forEach(rows::add);
        return result;
    }

    private static void requirePersonalChef(Actor actor) {
        if (!actor.personalSession() || actor.staffId() == null || !"CHEF".equals(actor.staffRole())) {
            throw preparationForbidden();
        }
    }

    private static void requireAllocatable(ItemState item) {
        if (!item.allergyCleared()) throw conflict("REVIEW_REQUIRED", "The item is held for allergy review.");
        if (item.chef() != null || !(item.preparation().equals("RECEIVED") || item.preparation().equals("PREPARING"))) {
            throw conflict("INVALID_TRANSITION", "Only unfinished items without a legacy owner support quantity allocations.");
        }
    }

    private static String allocationTransition(Allocation before, String expected, String next) {
        if (!before.status().equals(expected)) {
            throw conflict("INVALID_TRANSITION", "This allocation cannot advance to that state.");
        }
        return next;
    }

    private java.util.List<Allocation> allocations(UUID itemId) {
        return jdbc.sql("SELECT id,chef_id,quantity,status,version FROM order_item_allocation WHERE item_id=:item ORDER BY id")
                .param("item", itemId).query((row, index) -> new Allocation(row.getObject(1, UUID.class),
                        row.getObject(2, UUID.class), row.getInt(3), row.getString(4), row.getLong(5))).list();
    }

    private int purchasedQuantity(UUID itemId) {
        return jdbc.sql("SELECT (pricing->>'quantity')::int FROM accepted_order_item WHERE id=:item")
                .param("item", itemId).query(Integer.class).single();
    }

    private int allocatedQuantity(UUID itemId) {
        return jdbc.sql("SELECT coalesce(sum(quantity),0)::int FROM order_item_allocation WHERE item_id=:item AND status<>'RELEASED'")
                .param("item", itemId).query(Integer.class).single();
    }

    private void allocationEvent(Actor actor, Allocation allocation, long itemVersion, String action, UUID previousChef,
                                 UUID nextChef, String reason, Instant time) {
        jdbc.sql("""
                INSERT INTO order_item_allocation_event (allocation_id,allocation_version,item_version,action,
                    actor_staff_id,actor_credential_id,previous_chef_id,next_chef_id,quantity,reason,occurred_at)
                VALUES (:id,:version,:itemVersion,:action,:staff,:actor,:previous,:next,:quantity,:reason,:time)
                """).param("id", allocation.id()).param("version", allocation.version()).param("itemVersion", itemVersion)
                .param("action", action).param("staff", actor.staffId()).param("actor", actor.credentialId())
                .param("previous", previousChef).param("next", nextChef).param("quantity", allocation.quantity())
                .param("reason", reason).param("time", utc(time)).update();
    }

    private ObjectNode refreshAllocatedItem(Actor actor, UUID order, UUID item, Instant time) {
        refreshAllocationItem(actor, item);
        updateOrder(order, time);
        return readOrders("WHERE o.id=:id", Map.of("id", order)).getFirst().ticket(time);
    }

    private void releaseUnstartedAllocations(Actor actor, UUID item, long version, String reason, Instant time) {
        for (var allocation : allocations(item)) {
            if (!allocation.status().equals("CLAIMED")) continue;
            jdbc.sql("UPDATE order_item_allocation SET status='RELEASED',version=version+1 WHERE id=:id")
                    .param("id", allocation.id()).update();
            allocationEvent(actor, new Allocation(allocation.id(), allocation.chef(), allocation.quantity(),
                    "RELEASED", allocation.version()+1), version, "RELEASED", allocation.chef(), null, reason, time);
        }
    }

    private void requireLegacyLine(UUID item) {
        if (!allocations(item).isEmpty()) {
            throw conflict("ALLOCATION_REQUIRED", "Use the individual quantity allocations for this item.");
        }
    }

    @Transactional
    public ObjectNode changeOwnership(Actor actor, UUID itemId, String action, UUID target, String reason, long version) {
        UUID orderId = lockItemOrder(actor, itemId);
        var item = itemAtVersion(itemId, version);
        requireLegacyLine(itemId);
        if (!item.preparation().equals("RECEIVED") && !item.preparation().equals("PREPARING")) {
            throw conflict("INVALID_TRANSITION", "Only a queued or preparing item can change owner.");
        }
        UUID next;
        switch (action) {
            case "CLAIMED" -> {
                if (item.chef() != null) throw conflict("ITEM_ALREADY_CLAIMED", "The item already has a responsible Chef.");
                if (!"CHEF".equals(actor.staffRole())) throw preparationForbidden();
                next = actor.staffId();
            }
            case "RELEASED" -> {
                if (!java.util.Objects.equals(actor.staffId(), item.chef()) || item.chef() == null
                        || !item.preparation().equals("RECEIVED")) throw preparationForbidden();
                next = null;
            }
            case "REASSIGNED" -> {
                if (!actor.prioritySupervisor()) throw preparationForbidden();
                if (target.equals(item.chef())) throw conflict("INVALID_TRANSITION", "Choose a different Chef.");
                next = target;
            }
            default -> throw new IllegalArgumentException("Unknown ownership action");
        }
        if (next != null) {
            if (!item.allergyCleared()) throw conflict("REVIEW_REQUIRED", "Review the allergy hold before assigning preparation.");
            requireStation(actor.restaurantId(), next, item.station());
        }
        Instant time = now();
        jdbc.sql("UPDATE accepted_order_item SET claimed_by=:chef, version=version+1, updated_by=:actor WHERE id=:id")
                .param("chef", next).param("actor", actor.credentialId()).param("id", itemId).update();
        preparationEvent(actor, itemId, orderId, item, action, next, item.preparation(), reason, time);
        updateOrder(orderId, time);
        return readOrders("WHERE o.id=:id", Map.of("id", orderId)).getFirst().ticket(time);
    }

    private void requireStation(UUID restaurant, UUID chef, UUID station) {
        if (station == null || jdbc.sql("""
                SELECT s.id FROM staff_account s JOIN ordering_credential c ON c.id=s.credential_id
                JOIN kitchen_station_chef a ON a.chef_id=s.id JOIN kitchen_station k ON k.id=a.station_id
                WHERE s.id=:chef AND c.restaurant_id=:restaurant AND k.id=:station AND k.active AND s.enabled
                    AND s.staff_role='CHEF' AND NOT s.password_reset_required
                    AND s.available_until > now() AND c.revoked_at IS NULL AND c.expires_at > now()
                FOR SHARE OF s,c,a,k
                """).param("restaurant", restaurant).param("chef", chef).param("station", station)
                .query(UUID.class).optional().isEmpty()) {
            throw conflict("CHEF_NOT_AVAILABLE", "The item requires a Chef currently available and assigned to its active station.");
        }
    }

    private static OrderingProblem preparationForbidden() {
        return new OrderingProblem(403, "FORBIDDEN", "This action requires the responsible Chef or an authorized Supervisor.");
    }

    private void preparationEvent(Actor actor, UUID item, UUID order, ItemState before, String action, UUID nextChef,
                                  String nextStatus, String reason, Instant time) {
        jdbc.sql("""
                INSERT INTO item_preparation_history (item_id,order_id,item_version,action,actor_staff_id,actor_credential_id,
                    previous_chef_id,next_chef_id,previous_status,next_status,reason,occurred_at)
                VALUES (:item,:order,:version,:action,:staff,:credential,:previousChef,:nextChef,:previous,:next,:reason,:time)
                """).param("item", item).param("order", order).param("version", before.version() + 1).param("action", action)
                .param("staff", actor.staffId()).param("credential", actor.credentialId()).param("previousChef", before.chef())
                .param("nextChef", nextChef).param("previous", before.preparation()).param("next", nextStatus)
                .param("reason", reason).param("time", utc(time)).update();
    }

    public ObjectNode preparationHistory(Actor actor, UUID item) {
        var row = jdbc.sql("""
                SELECT i.order_id FROM accepted_order_item i JOIN accepted_order o ON o.id=i.order_id
                JOIN dining_session s ON s.id=o.session_id WHERE i.id=:item AND s.restaurant_id=:restaurant
                """).param("item", item).param("restaurant", actor.restaurantId()).query(UUID.class).optional()
                .orElseThrow(OrderingProblem::missing);
        var events = array();
        jdbc.sql("""
                SELECT h.*, actor.username, previous.username AS previous_chef, next.username AS next_chef
                FROM (
                    SELECT item_version, action, actor_staff_id, previous_chef_id, next_chef_id,
                        previous_status, next_status, reason, occurred_at, quantity
                    FROM item_preparation_history WHERE item_id=:item
                    UNION ALL
                    SELECT e.item_version,e.action,e.actor_staff_id,e.previous_chef_id,e.next_chef_id,
                        CASE WHEN e.action='HANDOFF' THEN 'READY' END,
                        CASE WHEN e.action='HANDOFF' THEN CASE s.mode WHEN 'DINE_IN' THEN 'SERVED' ELSE 'COLLECTED' END END,
                        e.reason,e.occurred_at,e.quantity
                    FROM order_item_allocation_event e JOIN order_item_allocation a ON a.id=e.allocation_id
                    JOIN accepted_order_item i ON i.id=a.item_id
                    JOIN accepted_order o ON o.id=i.order_id
                    JOIN dining_session s ON s.id=o.session_id
                    WHERE a.item_id=:item
                ) h LEFT JOIN staff_account actor ON actor.id=h.actor_staff_id
                LEFT JOIN staff_account previous ON previous.id=h.previous_chef_id
                LEFT JOIN staff_account next ON next.id=h.next_chef_id
                ORDER BY h.item_version
                """).param("item", item).query((record, index) -> object().put("version", record.getLong("item_version"))
                .put("action", record.getString("action")).put("actor", record.getString("username"))
                .put("quantity", record.getObject("quantity", Integer.class))
                .put("previousChef", record.getString("previous_chef")).put("nextChef", record.getString("next_chef"))
                .put("previousStatus", record.getString("previous_status")).put("nextStatus", record.getString("next_status"))
                .put("reason", record.getString("reason")).put("occurredAt", instant(record, "occurred_at").toString()))
                .list().forEach(events::add);
        return object().put("itemId", item.toString()).put("orderId", row.toString()).set("events", events);
    }

    public ObjectNode eligibleChefs(Actor actor, UUID item) {
        var chefs = array();
        jdbc.sql("""
                SELECT staff.id, staff.username FROM accepted_order_item i
                JOIN accepted_order o ON o.id=i.order_id JOIN dining_session s ON s.id=o.session_id
                JOIN kitchen_station k ON k.id=i.station_id JOIN kitchen_station_chef a ON a.station_id=k.id
                JOIN staff_account staff ON staff.id=a.chef_id JOIN ordering_credential c ON c.id=staff.credential_id
                WHERE i.id=:item AND s.restaurant_id=:restaurant AND c.restaurant_id=s.restaurant_id AND k.active
                    AND staff.enabled AND staff.staff_role='CHEF' AND NOT staff.password_reset_required AND staff.available_until > now()
                    AND c.revoked_at IS NULL AND c.expires_at > now() AND staff.id IS DISTINCT FROM i.claimed_by
                ORDER BY staff.username
                """).param("item", item).param("restaurant", actor.restaurantId())
                .query((row, index) -> object().put("id", row.getString(1)).put("username", row.getString(2)))
                .list().forEach(chefs::add);
        return object().set("chefs", chefs);
    }

    @Transactional
    public ObjectNode transition(Actor actor, UUID itemId, String next, long expectedVersion) {
        UUID orderId = lockItemOrder(actor, itemId);
        var item = itemAtVersion(itemId, expectedVersion);
        requireLegacyLine(itemId);
        if (!item.allergyCleared()) {
            throw conflict("REVIEW_REQUIRED", "The item is held for allergy review.");
        }
        if (!(item.preparation().equals("RECEIVED") && next.equals("PREPARING")
                || item.preparation().equals("PREPARING") && next.equals("READY"))) {
            throw conflict("INVALID_TRANSITION", "Only the next preparation state is permitted.");
        }
        if (actor.staffId() == null || !actor.staffId().equals(item.chef()) || !"CHEF".equals(actor.staffRole())) {
            throw preparationForbidden();
        }
        requireStation(actor.restaurantId(), actor.staffId(), item.station());
        Instant now = now();
        jdbc.sql("""
                UPDATE accepted_order_item SET preparation_status = :next, version = version + 1, updated_by = :actor,
                    preparation_started_at = CASE WHEN :next = 'PREPARING' THEN :time ELSE preparation_started_at END
                WHERE id = :id
                """).param("next", next).param("actor", actor.credentialId()).param("id", itemId).param("time", utc(now)).update();
        preparationEvent(actor, itemId, orderId, item, next.equals("PREPARING") ? "STARTED" : "READY",
                item.chef(), next, null, now);
        updateOrder(orderId, now);
        return readOrders("WHERE o.id = :id", Map.of("id", orderId)).getFirst().ticket(now);
    }

    @Transactional
    public ObjectNode review(Actor actor, UUID itemId, String decision, String reason, long expectedVersion) {
        if (!actor.personalSession() || actor.staffId() == null || !actor.allergyReviewer()) {
            throw new OrderingProblem(403, "FORBIDDEN", "A personal Chef session is required.");
        }
        UUID sessionId = jdbc.sql("""
                SELECT s.id FROM accepted_order_item i JOIN accepted_order o ON o.id=i.order_id
                JOIN dining_session s ON s.id=o.session_id WHERE i.id=:item AND s.restaurant_id=:restaurant FOR UPDATE OF s
                """).param("item", itemId).param("restaurant", actor.restaurantId()).query(UUID.class).optional()
                .orElseThrow(OrderingProblem::missing);
        var checkoutPayment = jdbc.sql("""
                SELECT c.payment_id FROM takeaway_checkout c JOIN payment_attempt p ON p.id=c.payment_id
                JOIN accepted_order_item i ON i.order_id=c.accepted_order_id
                WHERE c.session_id=:session AND i.id=:item AND p.status='SUCCEEDED'
                """).param("session", sessionId).param("item", itemId).query(UUID.class).optional();
        if (checkoutPayment.isEmpty()) Payments.requireMutable(jdbc, sessionId);
        UUID orderId = lockItemOrder(actor, itemId);
        var item = itemAtVersion(itemId, expectedVersion);
        if (!item.preparation().equals("RECEIVED") || !item.review().equals("PENDING_ALLERGY_REVIEW")) {
            throw conflict("INVALID_TRANSITION", "Only held, unstarted items can be reviewed.");
        }
        boolean approve = decision.equals("APPROVE");
        if (approve && item.knownIngredientConflict()) {
            throw conflict("REVIEW_REQUIRED", "An item with a known ingredient conflict must be declined.");
        }
        Instant now = now();
        jdbc.sql("""
                UPDATE accepted_order_item SET preparation_status = :prep, allergy_review_status = :review,
                    claimed_by = CASE WHEN :prep = 'CANCELLED' THEN NULL ELSE claimed_by END,
                    version = version + 1, updated_by = :actor WHERE id = :id
                """).param("prep", approve ? "RECEIVED" : "CANCELLED")
                .param("review", approve ? "APPROVED_FOR_PREPARATION" : "DECLINED")
                .param("actor", actor.credentialId()).param("id", itemId).update();
        long orderVersion = updateOrder(orderId, now);
        if (!approve) Payments.advanceBill(jdbc, sessionId);
        if (!approve && item.chef() != null) {
            preparationEvent(actor, itemId, orderId, item, "RELEASED", null, "CANCELLED", "Allergy decline", now);
        }
        jdbc.sql("""
                INSERT INTO order_item_allergy_review (item_id, previous_version, resulting_version,
                    order_version, reviewer_id, reviewer_staff_id, decision, reason, reviewed_at, affected_quantity)
                VALUES (:item, :previous, :result, :orderVersion, :actor, :staff, :decision, :reason, :time, :quantity)
                """).param("item", itemId).param("previous", item.version()).param("result", item.version() + 1)
                .param("orderVersion", orderVersion).param("actor", actor.credentialId()).param("staff", actor.staffId())
                .param("decision", decision).param("reason", reason).param("time", utc(now))
                .param("quantity", purchasedQuantity(itemId)).update();
        if (!approve) checkoutPayment.ifPresent(payment -> recordTakeawayRefund(itemId, payment));
        return readOrders("WHERE o.id = :id", Map.of("id", orderId)).getFirst().ticket(now);
    }

    @Transactional
    public ObjectNode rejectUnavailableTakeaway(Actor actor, UUID itemId, long version, String reason) {
        if (!actor.personalSession() || actor.staffId() == null || !"CHEF".equals(actor.staffRole())) {
            throw preparationForbidden();
        }
        var payment = jdbc.sql("""
                SELECT c.payment_id FROM takeaway_checkout c JOIN payment_attempt p ON p.id=c.payment_id
                JOIN accepted_order_item i ON i.order_id=c.accepted_order_id
                JOIN dining_session s ON s.id=c.session_id
                WHERE i.id=:item AND s.restaurant_id=:restaurant AND p.status='SUCCEEDED'
                FOR UPDATE OF s
                """).param("item", itemId).param("restaurant", actor.restaurantId()).query(UUID.class)
                .optional().orElseThrow(OrderingProblem::missing);
        UUID order = lockItemOrder(actor, itemId);
        var item = itemAtVersion(itemId, version);
        if (!item.preparation().equals("RECEIVED")) throw conflict("INVALID_TRANSITION", "Only unstarted items can be declined.");
        if (!item.allergyCleared()) throw conflict("REVIEW_REQUIRED", "Use the Chef allergy decision for this held item.");
        requireStation(actor.restaurantId(), actor.staffId(), item.station());
        Instant time = now();
        jdbc.sql("""
                UPDATE accepted_order_item SET preparation_status='CANCELLED',claimed_by=NULL,takeaway_rejected_order_id=order_id,
                    version=version+1,updated_by=:actor WHERE id=:id
                """).param("actor", actor.credentialId()).param("id", itemId).update();
        releaseUnstartedAllocations(actor, itemId, version+1, "Takeaway item unavailable", time);
        if (item.chef() != null) preparationEvent(actor, itemId, order, item, "RELEASED", null,
                "CANCELLED", "Takeaway item unavailable", time);
        long orderVersion = updateOrder(order, time);
        Payments.advanceBill(jdbc, jdbc.sql("SELECT session_id FROM accepted_order WHERE id=:id")
                .param("id", order).query(UUID.class).single());
        jdbc.sql("""
                INSERT INTO takeaway_item_rejection(item_id,chef_id,credential_id,item_version,order_version,reason)
                VALUES (:item,:chef,:credential,:itemVersion,:orderVersion,:reason)
                """).param("item", itemId).param("chef", actor.staffId()).param("credential", actor.credentialId())
                .param("itemVersion", version+1).param("orderVersion", orderVersion).param("reason", reason).update();
        recordTakeawayRefund(itemId, payment);
        return readOrders("WHERE o.id = :id", Map.of("id", order)).getFirst().ticket(time);
    }

    private void recordTakeawayRefund(UUID item, UUID payment) {
        jdbc.sql("""
                INSERT INTO takeaway_refund(item_id,payment_id,amount_minor)
                SELECT id,:payment,(pricing->>'extendedMinor')::bigint FROM accepted_order_item
                WHERE id=:item AND (pricing->>'extendedMinor')::bigint>0
                """).param("item", item).param("payment", payment).update();
    }

    private UUID lockItemOrder(Actor actor, UUID itemId) {
        return jdbc.sql("""
                SELECT o.id FROM accepted_order_item i JOIN accepted_order o ON o.id = i.order_id
                JOIN dining_session s ON s.id = o.session_id
                WHERE i.id = :item AND s.restaurant_id = :restaurant FOR UPDATE OF o
                """).param("item", itemId).param("restaurant", actor.restaurantId())
                .query(UUID.class).optional().orElseThrow(OrderingProblem::missing);
    }

    private ItemState itemAtVersion(UUID itemId, long expectedVersion) {
        var item = jdbc.sql("""
                SELECT preparation_status, allergy_review_status, version,
                    jsonb_array_length(allergy_risk->'ingredientMatches') > 0, claimed_by, station_id
                FROM accepted_order_item WHERE id = :id
                """).param("id", itemId)
                .query((row, index) -> new ItemState(row.getString(1), row.getString(2), row.getLong(3), row.getBoolean(4),
                        row.getObject(5, UUID.class), row.getObject(6, UUID.class)))
                .single();
        if (item.version() != expectedVersion) {
            throw conflict("VERSION_CONFLICT", "The item version changed. Reload the ticket.");
        }
        return item;
    }

    @Transactional(noRollbackFor = TakeawayCheckout.PickupRejected.class)
    public ObjectNode handoff(Actor actor, UUID orderId, String target, long expectedVersion, String proof) {
        if (!actor.personalSession() || actor.staffId() == null || !"WAITER".equals(actor.staffRole())) {
            throw new OrderingProblem(403, "FORBIDDEN", "Handoff requires a personal Waiter session.");
        }
        jdbc.sql("""
                SELECT s.id FROM dining_session s JOIN accepted_order o ON o.session_id=s.id
                WHERE o.id=:id AND s.restaurant_id=:restaurant FOR UPDATE OF s
                """).param("id", orderId).param("restaurant", actor.restaurantId()).query(UUID.class).optional()
                .orElseThrow(OrderingProblem::missing);
        var current = jdbc.sql("""
                SELECT o.status, o.version, s.mode, s.id AS session_id FROM accepted_order o JOIN dining_session s ON s.id = o.session_id
                WHERE o.id = :id AND s.restaurant_id = :restaurant FOR UPDATE OF o
                """).param("id", orderId).param("restaurant", actor.restaurantId())
                .query((row, index) -> new HandoffState(row.getString(1), row.getLong(2), row.getString(3), row.getObject("session_id", UUID.class)))
                .optional().orElseThrow(OrderingProblem::missing);
        if (current.version() != expectedVersion) {
            throw conflict("VERSION_CONFLICT", "The order version changed. Reload the ticket.");
        }
        StaffDuty.requireWaiter(jdbc, actor.staffId(), actor.restaurantId(), current.session());
        String expectedTarget = current.mode().equals("DINE_IN") ? "SERVED" : "COLLECTED";
        if (!target.equals(expectedTarget)) {
            throw conflict("INVALID_TRANSITION", "Handoff must match the service mode.");
        }
        if (TakeawayCheckout.required(jdbc, current.session())) {
            if (!current.status().equals("READY")) throw conflict("INVALID_TRANSITION", "The Takeaway order is not ready.");
            TakeawayCheckout.verifyCollection(jdbc, orderId, proof);
        } else if (proof != null) {
            throw OrderingProblem.bad("Pickup credentials do not apply to this order.");
        }
        Instant now = now();
        var candidates = jdbc.sql("""
                SELECT i.id,i.version,i.preparation_status,i.allergy_review_status,
                    EXISTS(SELECT 1 FROM order_item_allocation a WHERE a.item_id=i.id) AS allocated,
                    (i.pricing->>'quantity')::int AS quantity,i.claimed_by
                FROM accepted_order_item i
                WHERE i.order_id=:id AND i.preparation_status<>'CANCELLED'
                ORDER BY i.position FOR UPDATE OF i
                """).param("id", orderId).query((row, index) -> new HandoffItem(
                row.getObject("id", UUID.class), row.getLong("version"), row.getString("preparation_status"),
                row.getString("allergy_review_status"), row.getBoolean("allocated"), row.getInt("quantity"),
                row.getObject("claimed_by", UUID.class))).list();
        int handedOff = 0;
        boolean held = false;
        for (var item : candidates) {
            if (!item.allergyCleared()) {
                held = true;
                continue;
            }
            if (item.allocated()) {
                var ready = allocations(item.id()).stream().filter(allocation -> allocation.status().equals("READY")).toList();
                if (ready.isEmpty()) continue;
                for (var allocation : ready) {
                    jdbc.sql("UPDATE order_item_allocation SET status=:target,version=version+1 WHERE id=:id AND status='READY'")
                            .param("target", target).param("id", allocation.id()).update();
                    allocationEvent(actor, new Allocation(allocation.id(), allocation.chef(), allocation.quantity(),
                                    target, allocation.version()+1), item.version()+1, "HANDOFF",
                            allocation.chef(), allocation.chef(), null, now);
                    handedOff += allocation.quantity();
                }
                refreshAllocationItem(actor, item.id());
            } else if (item.preparation().equals("READY")) {
                jdbc.sql("""
                        INSERT INTO item_preparation_history (item_id,order_id,item_version,action,actor_staff_id,
                            actor_credential_id,previous_chef_id,next_chef_id,previous_status,next_status,occurred_at,quantity)
                        VALUES (:item,:order,:version,'HANDOFF',:staff,:actor,:chef,:chef,'READY',:target,:time,:quantity)
                        """).param("item", item.id()).param("order", orderId).param("version", item.version()+1)
                        .param("staff", actor.staffId()).param("actor", actor.credentialId()).param("chef", item.chef())
                        .param("target", target).param("time", utc(now)).param("quantity", item.quantity()).update();
                jdbc.sql("""
                        UPDATE accepted_order_item SET preparation_status=:target,version=version+1,updated_by=:actor
                        WHERE id=:item AND preparation_status='READY'
                        """).param("target", target).param("actor", actor.credentialId()).param("item", item.id()).update();
                handedOff += item.quantity();
            }
        }
        if (handedOff == 0) {
            throw conflict(held ? "REVIEW_REQUIRED" : "INVALID_TRANSITION",
                    held ? "No ready, allergy-cleared units are available for handoff."
                            : "There are no ready units available for handoff.");
        }
        updateOrder(orderId, now);
        Payments.autoClose(jdbc, current.session());
        var completed = readOrders("WHERE o.id = :id", Map.of("id", orderId)).getFirst();
        var ticket = completed.ticket(now);
        redactOperationsTicket(ticket, true);
        return ticket.put("completedAt", completed.completedAt());
    }

    private record HandoffState(String status, long version, String mode, UUID session) {}

    private record HandoffItem(UUID id, long version, String preparation, String review, boolean allocated,
                               int quantity, UUID chef) {
        boolean allergyCleared() {
            return review.equals("NOT_REQUIRED") || review.equals("APPROVED_FOR_PREPARATION");
        }
    }

    private void refreshAllocationItem(Actor actor, UUID item) {
        jdbc.sql("""
                WITH progress AS (
                    SELECT coalesce(sum(quantity) FILTER (WHERE status='READY'),0) AS ready,
                        coalesce(sum(quantity) FILTER (WHERE status IN ('SERVED','COLLECTED')),0) AS handed_off,
                        min(started_at) AS started
                    FROM order_item_allocation WHERE item_id=:item
                )
                UPDATE accepted_order_item i SET version=i.version+1,updated_by=:actor,
                    preparation_started_at=progress.started,
                    preparation_status=CASE
                        WHEN progress.handed_off=(i.pricing->>'quantity')::int
                            THEN (SELECT CASE WHEN s.mode='DINE_IN' THEN 'SERVED' ELSE 'COLLECTED' END
                                FROM accepted_order o JOIN dining_session s ON s.id=o.session_id WHERE o.id=i.order_id)
                        WHEN progress.ready+progress.handed_off=(i.pricing->>'quantity')::int THEN 'READY'
                        WHEN progress.started IS NOT NULL OR progress.handed_off>0 THEN 'PREPARING'
                        ELSE 'RECEIVED' END
                FROM progress WHERE i.id=:item
                """).param("item", item).param("actor", actor.credentialId()).update();
    }

    private long updateOrder(UUID orderId, Instant now) {
        var previous = jdbc.sql("""
                SELECT o.status,s.mode FROM accepted_order o JOIN dining_session s ON s.id=o.session_id
                WHERE o.id=:id FOR UPDATE OF o
                """).param("id", orderId).query((row, index) -> new String[]{row.getString(1), row.getString(2)}).single();
        var updated = jdbc.sql("""
                WITH remaining AS (
                    SELECT count(*) AS total,
                        count(*) FILTER (WHERE preparation_status IN ('READY','SERVED','COLLECTED')) AS ready_or_handed_off,
                        count(*) FILTER (WHERE preparation_status IN ('SERVED','COLLECTED')) AS handed_off,
                        count(*) FILTER (WHERE preparation_status = 'RECEIVED') AS received,
                        COALESCE(sum((pricing->>'extendedMinor')::bigint), 0) AS payable
                    FROM accepted_order_item WHERE order_id = :id AND preparation_status <> 'CANCELLED'
                )
                UPDATE accepted_order SET version = version + 1, payable_minor = remaining.payable,
                    status = CASE WHEN remaining.total = 0 THEN 'CANCELLED'
                                  WHEN remaining.handed_off = remaining.total
                                      THEN CASE WHEN :mode='DINE_IN' THEN 'SERVED' ELSE 'COLLECTED' END
                                  WHEN remaining.ready_or_handed_off = remaining.total THEN 'READY'
                                  WHEN remaining.received = remaining.total THEN 'RECEIVED'
                                  ELSE 'PREPARING' END
                FROM remaining WHERE id = :id RETURNING version,status
                """).param("id", orderId).param("mode", previous[1])
                .query((row, index) -> new OrderUpdate(row.getLong(1), row.getString(2))).single();
        outbox(orderId, updated.version(), "ORDER_UPDATED", now);
        String target = previous[1].equals("DINE_IN") ? "SERVED" : "COLLECTED";
        if (updated.status().equals(target)) {
            recordCompletedHandoff(orderId, previous[0], updated.version(), target, now);
        }
        return updated.version();
    }

    private record OrderUpdate(long version, String status) {}

    private void recordCompletedHandoff(UUID orderId, String previousStatus, long version, String target, Instant now) {
        var actor = jdbc.sql("""
                SELECT actor_credential_id,actor_staff_id FROM (
                    SELECT e.actor_credential_id,e.actor_staff_id,e.occurred_at
                    FROM order_item_allocation_event e JOIN order_item_allocation a ON a.id=e.allocation_id
                    JOIN accepted_order_item i ON i.id=a.item_id
                    WHERE i.order_id=:id AND e.action='HANDOFF'
                    UNION ALL
                    SELECT h.actor_credential_id,h.actor_staff_id,h.occurred_at
                    FROM item_preparation_history h WHERE h.order_id=:id AND h.action='HANDOFF'
                ) events ORDER BY occurred_at DESC,actor_credential_id DESC LIMIT 1
                """).param("id", orderId).query((row, index) -> new UUID[]{
                row.getObject(1, UUID.class), row.getObject(2, UUID.class)}).optional();
        if (actor.isEmpty()) return;
        jdbc.sql("""
                INSERT INTO order_handoff (order_id,staff_credential_id,status,previous_version,version,completed_at,
                    actor_staff_id,actor_role,previous_status)
                VALUES (:id,:credential,:status,:previous,:version,:now,:staff,'WAITER',:prior)
                ON CONFLICT (order_id) DO NOTHING
                """).param("id", orderId).param("credential", actor.get()[0]).param("status", target)
                .param("previous", version-1).param("version", version).param("now", utc(now))
                .param("staff", actor.get()[1]).param("prior", previousStatus).update();
    }

    private record ItemState(String preparation, String review, long version, boolean knownIngredientConflict,
                             UUID chef, UUID station) {
        boolean allergyCleared() {
            return review.equals("NOT_REQUIRED") || review.equals("APPROVED_FOR_PREPARATION");
        }
    }

    @Transactional
    public ObjectNode changePriority(Actor staff, String manager, UUID order, boolean rush, boolean enabled,
                                      String reason, long expectedVersion) {
        if (staff != null && !staff.prioritySupervisor()) {
            throw new OrderingProblem(403, "FORBIDDEN", "A Kitchen Supervisor or Manager is required.");
        }
        var current = jdbc.sql("""
                SELECT o.status, o.version, o.rush, o.delayed_override, o.delay_at FROM accepted_order o JOIN dining_session s ON s.id = o.session_id
                WHERE o.id = :id AND (:managerAccess OR s.restaurant_id = CAST(:restaurant AS uuid))
                FOR UPDATE OF o
                """).param("id", order).param("managerAccess", staff == null)
                .param("restaurant", staff == null ? null : staff.restaurantId())
                .query((row, index) -> new PriorityState(row.getString(1), row.getLong(2), row.getBoolean(3),
                        row.getObject(4, Boolean.class), row.getObject(5, java.time.OffsetDateTime.class)))
                .optional().orElseThrow(OrderingProblem::missing);
        if (current.version() != expectedVersion) throw conflict("VERSION_CONFLICT", "Reload the current order first.");
        if (!current.status().equals("RECEIVED") && !current.status().equals("PREPARING")) {
            throw conflict("INVALID_TRANSITION", "Priority changes apply to work waiting or in preparation.");
        }
        Instant now = now();
        long version = expectedVersion + 1;
        jdbc.sql((rush ? "UPDATE accepted_order SET rush" : "UPDATE accepted_order SET delayed_override")
                + " = :enabled, version = :version WHERE id = :id")
                .param("enabled", enabled).param("version", version).param("id", order).update();
        jdbc.sql("""
                INSERT INTO order_priority_audit (order_id, version, marker, enabled, reason,
                    staff_credential_id, manager_username, changed_at, previous_enabled, actor_staff_id)
                VALUES (:id, :version, :marker, :enabled, :reason, :staff, :manager, :now, :previous, :actor)
                """).param("id", order).param("version", version).param("marker", rush ? "RUSH" : "DELAYED")
                .param("enabled", enabled).param("reason", reason).param("staff", staff == null ? null : staff.credentialId())
                .param("manager", manager).param("now", utc(now))
                .param("previous", rush ? current.rush() : current.delayed(now))
                .param("actor", staff == null ? null : staff.staffId()).update();
        outbox(order, version, "ORDER_UPDATED", now);
        return readOrders("WHERE o.id = :id", Map.of("id", order)).getFirst().ticket(now);
    }

    private record PriorityState(String status, long version, boolean rush, Boolean delayOverride, java.time.OffsetDateTime delayAt) {
        boolean delayed(Instant now) {
            return delayOverride != null ? delayOverride : delayAt != null && !delayAt.toInstant().isAfter(now);
        }
    }

    private record OrderView(ObjectNode order, String destination, Instant delayAt, long sequence, String completedAt,
                             boolean rush, Boolean delayedOverride, JsonNode stationCodes, JsonNode itemChefs,
                             JsonNode handoff, Instant readyAt) {
        ObjectNode ticket(Instant now) {
            String status = order.path("status").asText();
            boolean active = status.equals("RECEIVED") || status.equals("PREPARING");
            ObjectNode ticket = object().put("serviceDestination", destination).put("priority", rush ? "RUSH" : "NORMAL")
                    .put("delayed", active && (delayedOverride == null ? delayAt != null && !delayAt.isAfter(now) : delayedOverride));
            if (delayAt != null) ticket.put("delayAt", delayAt.toString());
            if (!stationCodes.isEmpty()) ticket.set("stationCodes", stationCodes);
            if (!itemChefs.isEmpty()) ticket.set("itemChefs", itemChefs);
            if (handoff != null) ticket.set("handoff", handoff);
            if (readyAt != null) ticket.put("readyAt", readyAt.toString());
            return ticket.set("order", order);
        }
    }

    void requireCurrentHistory(UUID session) {
        if (jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM dining_session s JOIN dining_session newer ON newer.terminal_id=s.terminal_id
                    WHERE s.id=:id AND s.status='CLOSED' AND (newer.created_at,newer.id)>(s.created_at,s.id))
                """).param("id", session).query(Boolean.class).single()) throw OrderingProblem.missing();
    }

    private OrderView ownedOrder(Actor actor, UUID id) {
        return readOrders("""
                WHERE o.id = :id AND s.terminal_id = :terminal AND s.restaurant_id = :restaurant
                  AND s.terminal_released_at IS NULL AND (s.status<>'CLOSED' OR NOT EXISTS (SELECT 1 FROM dining_session newer
                      WHERE newer.terminal_id=s.terminal_id AND (newer.created_at,newer.id)>(s.created_at,s.id)))
                """,
                Map.of("id", id, "terminal", actor.terminalId(), "restaurant", actor.restaurantId()))
                .stream().findFirst().orElseThrow(OrderingProblem::missing);
    }

    private ObjectNode page(UUID restaurant, UUID sessionId, String rawCursor, int limit, boolean history) {
        return page(restaurant, sessionId, rawCursor, limit, history, null);
    }

    private ObjectNode page(UUID restaurant, UUID sessionId, String rawCursor, int limit, boolean history, Actor actor) {
        boolean kitchen = sessionId == null;
        UUID scope = kitchen ? restaurant : sessionId;
        boolean waiter = actor != null && "WAITER".equals(actor.staffRole());
        boolean limited = waiter || actor != null && "KITCHEN_WORKSTATION".equals(actor.scope());
        String cursorScope = (history ? "h:" : kitchen ? "k:" : "s:") + scope
                + (waiter ? "/" + actor.staffId() : limited ? "/shared" : "");
        Map<String, Object> parameters = new java.util.HashMap<>();
        parameters.put("scope", scope);
        if (waiter) parameters.put("staff", actor.staffId());
        String clause = !kitchen ? "o.session_id = :scope" : "s.restaurant_id = :scope AND "
                + (history ? "o.status IN ('READY', 'SERVED', 'COLLECTED', 'CANCELLED')"
                           : "o.status IN ('RECEIVED', 'PREPARING', 'READY')")
                + (waiter ? " AND EXISTS (SELECT 1 FROM staff_account a WHERE a.id=:staff AND "
                        + StaffDuty.VISIT_COVERAGE + ")" : "");
        Cursor cursor = rawCursor == null
                ? new Cursor(0, jdbc.sql("""
                        SELECT COALESCE(max(o.sequence), 0) FROM accepted_order o
                        JOIN dining_session s ON s.id = o.session_id WHERE
                        """ + clause).params(parameters).query(Long.class).single())
                : decodeCursor(rawCursor, cursorScope);
        parameters.put("after", cursor.after());
        parameters.put("through", cursor.through());
        parameters.put("limit", limit + 1);
        var rows = readOrders("WHERE " + clause + " " + """
                AND o.sequence > :after AND o.sequence <= :through ORDER BY o.sequence LIMIT :limit
                """, parameters);
        Instant now = now();
        ArrayNode list = array();
        rows.stream().limit(limit).forEach(row -> {
            ObjectNode entry = kitchen ? row.ticket(now) : row.order();
            if (limited) redactOperationsTicket(entry, waiter);
            if (history) entry.put("completedAt", row.completedAt());
            list.add(entry);
        });
        ObjectNode result = object();
        result.set(kitchen ? "tickets" : "orders", list);
        if (kitchen) result.put("asOf", now.toString());
        if (waiter && !history && rawCursor == null) {
            var recent = result.putArray("recentHandoffs");
            readOrders("""
                    WHERE s.restaurant_id=:scope AND o.status IN ('SERVED','COLLECTED','CANCELLED')
                        AND coalesce(h.completed_at,o.accepted_at)>=:recentSince
                        AND EXISTS (SELECT 1 FROM staff_account a WHERE a.id=:staff AND
                    """ + StaffDuty.VISIT_COVERAGE + """
                    )
                    ORDER BY coalesce(h.completed_at,o.accepted_at) DESC,o.sequence DESC LIMIT 25
                    """, Map.of("scope", scope, "staff", actor.staffId(), "recentSince", utc(now.minusSeconds(86400))))
                    .forEach(row -> {
                        var entry = row.ticket(now);
                        redactOperationsTicket(entry, true);
                        entry.put("completedAt", row.completedAt());
                        recent.add(entry);
                    });
        }
        return result.put("nextCursor", rows.size() > limit
                ? encodeCursor(cursorScope, rows.get(limit - 1).sequence(), cursor.through()) : null);
    }

    private static void redactOperationsTicket(ObjectNode ticket, boolean showSafetyStatus) {
        var order = (ObjectNode) ticket.path("order");
        order.retain("id", "sessionId", "version", "status", "mode", "acceptedAt", "orderNumber", "lines", "pickupProofRequired");
        order.putObject("visitAllergy").put("other", "").putArray("allergens");
        var legacyOwners = ticket.remove("itemChefs");
        order.path("lines").forEach(value -> {
            var line = (ObjectNode) value;
            String review = line.path("allergyReviewStatus").asText();
            boolean discloseStatus = showSafetyStatus && (review.equals("DECLINED") || review.equals("PENDING_ALLERGY_REVIEW"));
            line.retain("id", "version", "preparationStatus", "pricing", "quantityProgress");
            ((ObjectNode) line.path("pricing")).retain("name", "quantity", "packagedQuantity").putArray("options");
            if (showSafetyStatus && legacyOwners != null && legacyOwners.has(line.path("id").asText())
                    && line.path("quantityProgress").isNull()
                    && !"CANCELLED".equals(line.path("preparationStatus").asText())) {
                int quantity = line.path("pricing").path("quantity").asInt();
                String state = line.path("preparationStatus").asText();
                line.putObject("quantityProgress").put("allocated", quantity)
                        .put("preparing", state.equals("PREPARING") ? quantity : 0)
                        .put("ready", state.equals("READY") ? quantity : 0)
                        .put("handedOff", state.equals("SERVED") || state.equals("COLLECTED") ? quantity : 0)
                        .put("available", 0)
                        .put("outstanding", state.equals("SERVED") || state.equals("COLLECTED")
                                || state.equals("READY") || state.equals("CANCELLED") ? 0 : quantity);
            }
            line.put("preparationInstructions", "").put("allergyReviewStatus", discloseStatus ? review : "NOT_REQUIRED");
            line.putObject("allergy").put("other", "").putArray("allergens");
            var risk = line.putObject("allergyRisk").put("unresolved", false);
            risk.putArray("ingredientMatches");
            risk.putArray("crossContactMatches");
        });
    }

    static String encodeCursor(String scope, long after, long through) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(
                (scope + ":" + after + ":" + through).getBytes(StandardCharsets.UTF_8));
    }

    static Cursor decodeCursor(String value, String scope) {
        try {
            if (value.isEmpty() || value.length() > 500) {
                throw new IllegalArgumentException();
            }
            String[] parts = new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8).split(":");
            if (parts.length == 4 && (parts[0] + ":" + parts[1]).equals(scope)) {
                long after = Long.parseLong(parts[2]);
                long through = Long.parseLong(parts[3]);
                if (after > 0 && through >= after && value.equals(encodeCursor(scope, after, through))) {
                    return new Cursor(after, through);
                }
            }
        } catch (IllegalArgumentException ignored) {
            // Invalid cursors always receive the same contract error.
        }
        throw OrderingProblem.bad("Invalid paging cursor.");
    }

    private List<OrderView> readOrders(String clause, Map<String, ?> parameters) {
        return jdbc.sql("""
                SELECT o.id, o.session_id, o.accepted_at, o.status, o.version, o.visit_allergy,
                    o.payable_minor, o.delay_at, o.sequence, s.mode, s.table_number, s.pickup_reference, s.takeaway_payment_first, h.completed_at,
                    CASE WHEN o.status='READY' THEN (SELECT event.occurred_at FROM ordering_outbox event
                        WHERE event.order_id=o.id AND event.order_version=o.version) END AS ready_at,
                    o.rush, o.delayed_override, h.actor_staff_id, h.actor_role, h.previous_status AS handoff_previous_status,
                    h.status AS handoff_status, h.previous_version AS handoff_previous_version, h.version AS handoff_version,
                    waiter.username AS handoff_actor,
                    (SELECT f.rating FROM accepted_order_feedback f WHERE f.order_id=o.id AND f.item_id IS NULL) AS feedback_rating,
                    h.order_id IS NOT NULL
                        AND EXISTS (SELECT 1 FROM accepted_order_item i WHERE i.order_id=o.id
                            AND i.preparation_status IN ('SERVED','COLLECTED'))
                        AND NOT EXISTS (SELECT 1 FROM accepted_order_item i WHERE i.order_id=o.id
                            AND i.preparation_status NOT IN ('SERVED','COLLECTED','CANCELLED')) AS feedback_eligible,
                    (SELECT jsonb_object_agg(i.id, station.code) FROM accepted_order_item i
                     JOIN kitchen_station station ON station.id = i.station_id WHERE i.order_id = o.id) AS station_codes,
                    (SELECT jsonb_object_agg(i.id, jsonb_build_object('id', chef.id, 'username', chef.username,
                        'onDuty', chef.enabled AND NOT chef.password_reset_required AND coalesce(chef.available_until > now(), false)
                            AND auth.revoked_at IS NULL AND auth.expires_at > now()))
                     FROM accepted_order_item i JOIN staff_account chef ON chef.id=i.claimed_by
                     JOIN ordering_credential auth ON auth.id=chef.credential_id
                     WHERE i.order_id=o.id) AS item_chefs,
                    (SELECT jsonb_agg(jsonb_build_object(
                        'id', i.id, 'pricing', i.pricing, 'allergy', i.allergy,
                        'preparationInstructions', i.instructions, 'preparationStatus', i.preparation_status,
                        'allergyReviewStatus', i.allergy_review_status, 'allergyRisk', CASE
                            WHEN i.allergy_review_status = 'APPROVED_FOR_PREPARATION'
                            THEN jsonb_set(i.allergy_risk, '{unresolved}', 'false') ELSE i.allergy_risk END,
                        'version', i.version, 'billable', i.preparation_status <> 'CANCELLED',
                        'quantityProgress', (SELECT CASE WHEN count(*)>0 THEN jsonb_build_object(
                            'allocated', coalesce(sum(a.quantity) FILTER (WHERE a.status<>'RELEASED'),0),
                            'preparing', coalesce(sum(a.quantity) FILTER (WHERE a.status='PREPARING'),0),
                            'ready', coalesce(sum(a.quantity) FILTER (WHERE a.status='READY'),0),
                            'handedOff', coalesce(sum(a.quantity) FILTER (WHERE a.status IN ('SERVED','COLLECTED')),0),
                            'available', CASE WHEN i.preparation_status='CANCELLED' THEN 0
                                ELSE (i.pricing->>'quantity')::int -
                                    coalesce(sum(a.quantity) FILTER (WHERE a.status<>'RELEASED'),0) END,
                            'outstanding', CASE WHEN i.preparation_status='CANCELLED' THEN 0
                                ELSE (i.pricing->>'quantity')::int -
                                    coalesce(sum(a.quantity) FILTER (WHERE a.status IN ('READY','SERVED','COLLECTED')),0) END)
                            END FROM order_item_allocation a WHERE a.item_id=i.id),
                        'feedbackEligible', h.order_id IS NOT NULL AND i.preparation_status IN ('SERVED','COLLECTED'),
                        'feedbackRating', (SELECT f.rating FROM accepted_order_feedback f WHERE f.item_id=i.id),
                        'customerChangeAllowed', i.preparation_status='RECEIVED' AND change_block.reason IS NULL,
                        'customerChangeBlockedReason', CASE
                            WHEN i.preparation_status='CANCELLED' THEN 'ITEM_CANCELLED'
                            WHEN i.preparation_status<>'RECEIVED' THEN 'PREPARATION_STARTED'
                            ELSE change_block.reason END,
                        'reviewMessage', CASE i.allergy_review_status
                            WHEN 'APPROVED_FOR_PREPARATION' THEN 'The chef cleared this item for preparation.'
                            WHEN 'DECLINED' THEN 'The kitchen cannot safely prepare this item.' END,
                        'activeSubstitution', NULL
                    ) ORDER BY i.position) FROM accepted_order_item i WHERE i.order_id = o.id) AS lines
                FROM accepted_order o JOIN dining_session s ON s.id = o.session_id
                CROSS JOIN LATERAL (SELECT CASE
                    WHEN EXISTS(SELECT 1 FROM payment_attempt p WHERE p.session_id=s.id AND p.status='SUCCEEDED')
                        THEN 'ALREADY_SETTLED'
                    WHEN EXISTS(SELECT 1 FROM payment_attempt p WHERE p.session_id=s.id AND p.status='PENDING')
                        THEN 'PAYMENT_PENDING'
                    WHEN s.status='EXPIRED' OR s.status='OPEN' AND s.expires_at<=now() THEN 'VISIT_EXPIRED'
                    WHEN s.status<>'OPEN' THEN 'VISIT_CLOSED'
                    END AS reason) change_block
                LEFT JOIN order_handoff h ON h.order_id = o.id
                LEFT JOIN staff_account waiter ON waiter.id = h.actor_staff_id
                """ + clause).params(parameters).query((row, index) -> {
            ObjectNode order = object().put("orderNumber", "#"+row.getLong("sequence")).put("id", row.getString("id")).put("sessionId", row.getString("session_id"))
                    .put("mode", row.getString("mode")).put("status", row.getString("status"))
                    .put("acceptedAt", instant(row, "accepted_at").toString()).put("version", row.getLong("version"));
            if (row.getBoolean("takeaway_payment_first")) order.put("pickupProofRequired", true);
            order.put("feedbackEligible", row.getBoolean("feedback_eligible"))
                    .put("feedbackRating", row.getObject("feedback_rating", Integer.class));
            order.set("visitAllergy", parse(row.getString("visit_allergy")));
            order.set("lines", parse(row.getString("lines")));
            order.set("totals", OrderingPricing.totals(row.getLong("payable_minor")));
            String destination = row.getString("mode").equals("DINE_IN")
                    ? "Table " + row.getString("table_number") : row.getString("pickup_reference");
            var completed = row.getObject("completed_at", OffsetDateTime.class);
            var handoff = completed == null ? null : object().put("actorStaffId", row.getString("actor_staff_id"))
                    .put("actorRole", row.getString("actor_role")).put("actor", row.getString("handoff_actor"))
                    .put("previousStatus", row.getString("handoff_previous_status")).put("status", row.getString("handoff_status"))
                    .put("previousVersion", row.getLong("handoff_previous_version")).put("version", row.getLong("handoff_version"))
                    .put("completedAt", completed.toInstant().toString());
            String stationCodes = row.getString("station_codes");
            String itemChefs = row.getString("item_chefs");
            var readyAt = row.getObject("ready_at", OffsetDateTime.class);
            return new OrderView(order, destination, row.getObject("delay_at", OffsetDateTime.class) == null ? null : instant(row, "delay_at"), row.getLong("sequence"),
                    completed == null ? null : completed.toInstant().toString(), row.getBoolean("rush"),
                    row.getObject("delayed_override", Boolean.class), stationCodes == null ? object() : parse(stationCodes),
                    itemChefs == null ? object() : parse(itemChefs), handoff, readyAt == null ? null : readyAt.toInstant());
        }).list();
    }

    private Device device(Actor actor, boolean lock) {
        return jdbc.sql("""
                SELECT t.id, d.id AS table_id, d.display_number, t.version FROM ordering_terminal t
                LEFT JOIN ordering_table d ON d.id = t.table_id AND d.enabled
                WHERE t.id = :terminal AND t.restaurant_id = :restaurant AND t.enabled
                """ + (lock ? " FOR UPDATE OF t" : "")).param("terminal", actor.terminalId())
                .param("restaurant", actor.restaurantId()).query((row, index) -> new Device(row.getObject(1, UUID.class),
                        row.getObject(2, UUID.class), row.getString(3), row.getLong(4))).optional()
                .orElseThrow(OrderingProblem::missing);
    }

    Session ownedSession(Actor actor, UUID id, boolean lock) {
        return jdbc.sql("""
                SELECT * FROM dining_session WHERE id = :id AND terminal_id = :terminal AND restaurant_id = :restaurant
                  AND terminal_released_at IS NULL
                """ + (lock ? " FOR UPDATE" : "")).param("id", id).param("terminal", actor.terminalId())
                .param("restaurant", actor.restaurantId()).query(OrderingService::sessionRow).optional()
                .orElseThrow(OrderingProblem::missing);
    }

    private static Session sessionRow(ResultSet row, int index) throws SQLException {
        return new Session(row.getObject("id", UUID.class), row.getString("mode"), row.getObject("table_id", UUID.class),
                row.getString("table_number"), row.getString("pickup_reference"), row.getString("status"),
                instant(row, "created_at"), instant(row, "expires_at"), instant(row, "closed_at"), row.getBoolean("takeaway_payment_first"));
    }

    private static ObjectNode sessionJson(Session session, Instant now) {
        ObjectNode result = object().put("id", session.id().toString()).put("mode", session.mode())
                .put("status", session.currentStatus(now)).put("createdAt", session.createdAt().toString())
                .put("expiresAt", session.expiresAt().toString());
        if (session.paymentFirst()) result.put("takeawayPaymentFirst", true);
        result.put("closedAt", session.closedAt() == null ? null : session.closedAt().toString());
        if (session.mode().equals("DINE_IN")) {
            result.set("table", table(session.tableId(), session.tableNumber()));
        } else {
            result.put("pickupReference", session.pickup());
        }
        return result;
    }

    private static JsonNode table(UUID id, String display) {
        return id == null ? JSON.nullNode() : object().put("id", id.toString()).put("displayNumber", display);
    }

    private void outbox(UUID id, long version, String event, Instant now) {
        jdbc.sql("""
                INSERT INTO ordering_outbox (id, order_id, order_version, event_type, occurred_at)
                VALUES (:id, :order, :version, :event, :time)
                """).param("id", UUID.randomUUID()).param("order", id).param("version", version)
                .param("event", event).param("time", utc(now)).update();
    }

    private static OrderingProblem unusableQuote() {
        return conflict("QUOTE_EXPIRED", "The quote is unavailable. Request a new quote.");
    }

    private static Instant instant(ResultSet row, String name) throws SQLException {
        var result = row.getObject(name, OffsetDateTime.class);
        return result == null ? null : result.toInstant();
    }

    private static Instant now() { return Instant.now().truncatedTo(ChronoUnit.MILLIS); }
    private static OffsetDateTime utc(Instant instant) { return instant.atOffset(ZoneOffset.UTC); }
}
