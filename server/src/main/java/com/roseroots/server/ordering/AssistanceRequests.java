package com.roseroots.server.ordering;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static com.roseroots.server.ordering.OrderingJson.*;
import static com.roseroots.server.ordering.OrderingProblem.conflict;
import static com.roseroots.server.ordering.OrderingSecurity.Actor;

@Service
@Profile("catalog")
class AssistanceRequests {
    private static final List<String> STATES = List.of("SUBMITTED", "ACKNOWLEDGED", "IN_PROGRESS", "COMPLETED");
    private static final String ROWS = """
            SELECT a.*, s.mode, s.table_number, s.pickup_reference, o.sequence AS order_number, o.status AS order_status,
                o.accepted_at AS order_accepted_at, o.rush AS order_rush,
                o.status IN ('RECEIVED','PREPARING') AND
                    coalesce(o.delayed_override, o.delay_at <= now(), false) AS order_delayed,
                coalesce((SELECT jsonb_agg(jsonb_build_object('action', t.concern_action,
                    'message', t.response, 'at', t.occurred_at, 'version', t.version) ORDER BY t.version)
                    FROM assistance_transition t WHERE t.request_id=a.id AND t.concern_action IS NOT NULL), '[]') AS events
            FROM assistance_request a JOIN dining_session s ON s.id = a.session_id
            LEFT JOIN accepted_order o ON o.id=a.order_id AND o.session_id=a.session_id
            """;
    private final JdbcClient jdbc;
    private final OrderingService ordering;

    AssistanceRequests(JdbcClient jdbc, OrderingService ordering) {
        this.jdbc = jdbc;
        this.ordering = ordering;
    }

    @Transactional
    public OrderingService.Result submit(Actor actor, UUID session, UUID key, String type, String note, UUID order) {
        ordering.ownedSession(actor, session, false);
        boolean concern = type.equals("ORDER_ENQUIRY") || type.equals("ORDER_DELAY");
        if (concern != (order != null)) throw OrderingProblem.bad("Select the order for this concern.");
        if (!type.equals("OTHER") && !concern && !note.isEmpty()) {
            throw new OrderingProblem(422, "INVALID_SELECTION", "A note is allowed for Other Assistance only.");
        }
        var input = object().put("type", type).put("note", note);
        if (concern) input.put("orderId", order.toString());
        byte[] fingerprint = digest(input.toString());
        boolean locked = jdbc.sql("SELECT pg_try_advisory_xact_lock(hashtextextended(:scope, 0))")
                .param("scope", "assistance/" + session + "/" + key).query(Boolean.class).single();
        if (!locked) {
            throw conflict("IDEMPOTENCY_IN_PROGRESS", "The assistance request is still being committed.");
        }
        var prior = jdbc.sql(ROWS + "WHERE a.session_id = :session AND a.submission_key = :key")
                .param("session", session).param("key", key).query(AssistanceRequests::row).optional();
        if (prior.isPresent()) {
            var request = prior.get();
            if (!MessageDigest.isEqual(request.fingerprint(), fingerprint)) {
                throw conflict("IDEMPOTENCY_CONFLICT", "This key already accepted a different assistance request.");
            }
            return new OrderingService.Result(200, request.replay());
        }
        var owned = ordering.ownedSession(actor, session, true);
        // Serialize insert order within the restaurant so cursor high-water marks are stable.
        jdbc.sql("SELECT id FROM ordering_restaurant WHERE id = :id FOR UPDATE")
                .param("id", actor.restaurantId()).query(UUID.class).single();
        OffsetDateTime now = now();
        owned.requireOpen(now.toInstant());
        if (concern) {
            jdbc.sql("SELECT id FROM accepted_order WHERE id=:id AND session_id=:session")
                    .param("id", order).param("session", session).query(UUID.class).optional()
                    .orElseThrow(OrderingProblem::missing);
            if (jdbc.sql("SELECT EXISTS(SELECT 1 FROM assistance_request WHERE order_id=:id AND type=:type AND status<>'COMPLETED')")
                    .param("id", order).param("type", type).query(Boolean.class).single()) {
                throw conflict("OPEN_CONCERN_EXISTS", "An open request already exists for this order and category.");
            }
        }
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO assistance_request (id, session_id, submission_key, input_sha256, type, note, order_id,
                    status, submitted_at, updated_at)
                VALUES (:id, :session, :key, :hash, :type, :note, :order, 'SUBMITTED', :now, :now)
                """).param("id", id).param("session", session).param("key", key).param("hash", fingerprint)
                .param("type", type).param("note", note).param("order", order).param("now", now).update();
        return new OrderingService.Result(201, request(id, actor.restaurantId(), false).json());
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ObjectNode page(Actor actor, UUID session, String cursor, int limit) {
        boolean kitchen = session == null;
        if (!kitchen) ordering.ownedSession(actor, session, false);
        UUID scope = kitchen ? actor.restaurantId() : session;
        boolean waiter = kitchen && "WAITER".equals(actor.staffRole());
        String cursorScope = (kitchen ? "ak:" : "as:") + scope + (waiter ? "/" + actor.staffId() : "");
        boolean supervisor = kitchen && actor.personalSession() && actor.prioritySupervisor();
        String condition = kitchen ? "s.restaurant_id = :scope" + (waiter || supervisor ? "" : " AND a.order_id IS NULL")
                : "a.session_id = :scope";
        OrderingService.Cursor bounds = cursor == null
                ? new OrderingService.Cursor(0, jdbc.sql("""
                        SELECT COALESCE(max(a.sequence), 0) FROM assistance_request a
                        JOIN dining_session s ON s.id = a.session_id WHERE
                        """ + condition).param("scope", scope).query(Long.class).single())
                : OrderingService.decodeCursor(cursor, cursorScope);
        String area = waiter ? " AND EXISTS (SELECT 1 FROM staff_account w WHERE w.id=:staff AND "
                + StaffDuty.VISIT_COVERAGE.replace("a.", "w.")
                + ")" : "";
        var query = jdbc.sql(ROWS + "WHERE " + condition + " " + area + """
                 AND a.sequence > :after AND a.sequence <= :through ORDER BY a.sequence LIMIT :limit
                """).param("scope", scope).param("after", bounds.after()).param("through", bounds.through())
                .param("limit", limit + 1);
        if (waiter) query.param("staff", actor.staffId());
        var rows = query.query(AssistanceRequests::row).list();
        var entries = array();
        rows.stream().limit(limit).forEach(row -> {
            var entry = kitchen ? row.staffJson() : row.json();
            if (kitchen && "KITCHEN_WORKSTATION".equals(actor.scope())) entry.put("note", "");
            entries.add(entry);
        });
        return object().put("nextCursor", rows.size() > limit
                        ? OrderingService.encodeCursor(cursorScope, rows.get(limit - 1).sequence(), bounds.through()) : null)
                .set("requests", entries);
    }

    @Transactional
    public ObjectNode transition(Actor actor, UUID id, String next, long expectedVersion) {
        Request row = request(id, actor.restaurantId(), true);
        if (row.order() != null) throw conflict("INVALID_TRANSITION", "Use the order concern actions.");
        if (row.version() != expectedVersion) {
            throw conflict("VERSION_CONFLICT", "The assistance request changed. Reload the queue.");
        }
        StaffDuty.requireWaiter(jdbc, actor.staffId(), actor.restaurantId(), UUID.fromString(row.session()));
        if (row.owner() != null && !row.owner().equals(actor.staffId())
                || row.owner() == null && !row.status().equals("SUBMITTED")) {
            throw conflict("ASSISTANCE_OWNERSHIP_REQUIRED", "This request needs its assigned Waiter or Supervisor reassignment.");
        }
        int step = STATES.indexOf(row.status()) + 1;
        if (step >= STATES.size() || !STATES.get(step).equals(next)) {
            throw conflict("INVALID_TRANSITION", "Advance assistance one state at a time.");
        }
        OffsetDateTime stamp = now();
        if (stamp.isBefore(row.updatedAt())) stamp = row.updatedAt();
        jdbc.sql("""
                UPDATE assistance_request SET status = :status, version = version + 1, updated_at = :now, owner_staff_id=:staff WHERE id = :id
                """).param("status", next).param("now", stamp).param("id", id).param("staff", actor.staffId()).update();
        jdbc.sql("""
                INSERT INTO assistance_transition (request_id, staff_credential_id, from_status, to_status, version, occurred_at, actor_staff_id)
                VALUES (:id, :actor, :previous, :status, :version, :now, :staff)
                """).param("id", id).param("actor", actor.credentialId()).param("previous", row.status())
                .param("status", next).param("version", row.version() + 1).param("now", stamp).param("staff", actor.staffId()).update();
        if (next.equals("COMPLETED")) {
            UUID session = UUID.fromString(row.session());
            jdbc.sql("SELECT id FROM dining_session WHERE id=:id FOR UPDATE")
                    .param("id", session).query(UUID.class).single();
            Payments.autoClose(jdbc, session);
        }
        return request(id, actor.restaurantId(), false).staffJson();
    }

    @Transactional
    public ObjectNode concern(Actor actor, UUID id, String action, long version, String response) {
        var initial = request(id, actor.restaurantId(), false);
        if (initial.order() == null) throw OrderingProblem.missing();
        UUID session = UUID.fromString(initial.session());
        jdbc.sql("SELECT id FROM dining_session WHERE id=:id FOR UPDATE").param("id", session).query(UUID.class).single();
        Request row = request(id, actor.restaurantId(), true);
        boolean supervisor = actor.personalSession() && actor.prioritySupervisor();
        if (!supervisor) {
            StaffDuty.requireWaiter(jdbc, actor.staffId(), actor.restaurantId(), session);
            if (row.owner() != null && !row.owner().equals(actor.staffId())
                    || row.owner() == null && !row.status().equals("SUBMITTED")) {
                throw conflict("ASSISTANCE_OWNERSHIP_REQUIRED", "Only the responsible Waiter may act on this request.");
            }
        }
        if (row.version() != version) throw conflict("VERSION_CONFLICT", "Reload the request.");
        String next = switch (action) {
            case "ACKNOWLEDGE" -> !supervisor && row.status().equals("SUBMITTED") ? "ACKNOWLEDGED" : null;
            case "ESCALATE" -> !supervisor && row.status().equals("ACKNOWLEDGED") ? "ESCALATED" : null;
            case "RESPOND", "RESOLVE" -> (supervisor ? row.status().equals("ESCALATED")
                    : row.status().equals("ACKNOWLEDGED") || row.status().equals("ESCALATED"))
                    ? (action.equals("RESOLVE") ? "COMPLETED" : row.status()) : null;
            default -> null;
        };
        if (next == null) throw conflict("INVALID_TRANSITION", "This action is unavailable for the current request state.");
        var stamp = now();
        if (stamp.isBefore(row.updatedAt())) stamp = row.updatedAt();
        jdbc.sql("""
                UPDATE assistance_request SET status=:next,version=version+1,updated_at=:stamp,
                    owner_staff_id=coalesce(owner_staff_id,:owner) WHERE id=:id
                """).param("next", next).param("stamp", stamp).param("owner", supervisor ? null : actor.staffId())
                .param("id", id).update();
        jdbc.sql("""
                INSERT INTO assistance_transition(request_id,staff_credential_id,actor_staff_id,from_status,to_status,
                    version,occurred_at,concern_action,response)
                VALUES (:id,:credential,:staff,:previous,:next,:version,:stamp,:action,:response)
                """).param("id", id).param("credential", actor.credentialId()).param("staff", actor.staffId())
                .param("previous", row.status()).param("next", next).param("version", version+1).param("stamp", stamp)
                .param("action", action).param("response", response).update();
        if (next.equals("COMPLETED")) Payments.autoClose(jdbc, session);
        return request(id, actor.restaurantId(), false).staffJson();
    }

    com.fasterxml.jackson.databind.JsonNode eligibleWaiters(Actor actor, UUID id) {
        var row = request(id, actor.restaurantId(), false);
        var result = array();
        jdbc.sql("""
                SELECT a.id,a.username FROM staff_account a JOIN ordering_credential c ON c.id=a.credential_id
                JOIN dining_session s ON s.id=:session AND s.restaurant_id=c.restaurant_id
                WHERE c.restaurant_id=:restaurant AND a.staff_role='WAITER' AND a.enabled
                  AND NOT a.password_reset_required AND a.available_until>now()
                  AND c.revoked_at IS NULL AND c.expires_at>now()
                  AND a.archived_at IS NULL AND
                """ + StaffDuty.VISIT_COVERAGE + """
                ORDER BY a.username
                """).param("session", UUID.fromString(row.session())).param("restaurant", actor.restaurantId())
                .query((r, i) -> object().put("id",r.getString(1)).put("username",r.getString(2)))
                .list().stream().filter(w -> row.owner() == null || !row.owner().toString().equals(w.path("id").asText()))
                .forEach(result::add);
        return result;
    }

    @Transactional
    public ObjectNode reassign(Actor actor, UUID id, UUID waiter, long version, String reason) {
        var row = request(id, actor.restaurantId(), true);
        if (row.version() != version) throw conflict("VERSION_CONFLICT", "Reload the request.");
        if (row.status().equals("COMPLETED") || waiter.equals(row.owner())) {
            throw conflict("INVALID_TRANSITION", "Select another Waiter for an unfinished request.");
        }
        StaffDuty.requireWaiter(jdbc, waiter, actor.restaurantId(), UUID.fromString(row.session()));
        jdbc.sql("UPDATE assistance_request SET owner_staff_id=:waiter, version=version+1, updated_at=now() WHERE id=:id")
                .param("id", id).param("waiter", waiter).update();
        jdbc.sql("""
                INSERT INTO assistance_reassignment(request_id,version,supervisor_id,previous_waiter_id,waiter_id,reason)
                VALUES (:id,:version,:supervisor,:previous,:waiter,:reason)
                """).param("id", id).param("version", version+1).param("supervisor", actor.staffId())
                .param("previous", row.owner()).param("waiter", waiter).param("reason", reason).update();
        return request(id, actor.restaurantId(), false).staffJson();
    }

    private Request request(UUID id, UUID restaurant, boolean lock) {
        return jdbc.sql(ROWS + "WHERE a.id = :id AND s.restaurant_id = :restaurant" + (lock ? " FOR UPDATE OF a" : ""))
                .param("id", id).param("restaurant", restaurant).query(AssistanceRequests::row).optional()
                .orElseThrow(OrderingProblem::missing);
    }

    private static Request row(ResultSet row, int index) throws SQLException {
        String mode = row.getString("mode");
        return new Request(row.getString("id"), row.getString("session_id"), mode,
                mode.equals("DINE_IN") ? "Table " + row.getString("table_number") : row.getString("pickup_reference"),
                row.getString("type"), row.getString("note"), row.getString("status"),
                row.getObject("submitted_at", OffsetDateTime.class), row.getObject("updated_at", OffsetDateTime.class),
                row.getLong("version"), row.getLong("sequence"), row.getBytes("input_sha256"), row.getObject("owner_staff_id", UUID.class),
                row.getObject("order_id", UUID.class), row.getLong("order_number"), row.getString("order_status"),
                row.getObject("order_accepted_at", OffsetDateTime.class), row.getBoolean("order_rush"),
                row.getBoolean("order_delayed"), row.getString("events"));
    }

    private record Request(String id, String session, String mode, String destination, String type, String note,
                           String status, OffsetDateTime submittedAt, OffsetDateTime updatedAt, long version,
                           long sequence, byte[] fingerprint, UUID owner, UUID order, long orderNumber, String orderStatus,
                           OffsetDateTime acceptedAt, boolean rush, boolean delayed, String events) {
        ObjectNode staffJson() { return json().put("ownerStaffId", owner == null ? null : owner.toString()); }

        ObjectNode json() {
            var json = object().put("id", id).put("sessionId", session).put("mode", mode)
                    .put("serviceDestination", destination).put("type", type).put("note", note).put("status", status)
                    .put("submittedAt", submittedAt.toInstant().toString()).put("updatedAt", updatedAt.toInstant().toString())
                    .put("version", version);
            if (order != null) {
                json.put("orderId", order.toString()).put("orderNumber", "#" + orderNumber).put("orderStatus", orderStatus)
                        .put("orderAcceptedAt", acceptedAt.toInstant().toString()).put("orderRush", rush)
                        .put("orderDelayed", delayed);
                json.set("events", parse(events));
            }
            return json;
        }

        ObjectNode replay() { return order != null ? json() : json().put("status", "SUBMITTED").put("version", 1)
                .put("updatedAt", submittedAt.toInstant().toString()); }
    }

    private static OffsetDateTime now() { return OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS); }
}
