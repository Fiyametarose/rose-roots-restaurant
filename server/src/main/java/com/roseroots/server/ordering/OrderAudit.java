package com.roseroots.server.ordering;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static com.roseroots.server.ordering.OrderingJson.*;

@Service
@Profile("catalog")
class OrderAudit {
    private final JdbcClient jdbc;

    OrderAudit(JdbcClient jdbc) { this.jdbc = jdbc; }

    private static final String OPERATIONS = """
            WITH selected AS (SELECT o.id,o.session_id,s.mode FROM accepted_order o
                JOIN dining_session s ON s.id=o.session_id WHERE o.id=:id),
            items AS (SELECT i.id, i.pricing->>'name' AS dish,o.mode FROM accepted_order_item i
                JOIN selected o ON o.id=i.order_id),
            requests AS (SELECT r.* FROM assistance_request r JOIN selected o ON o.session_id=r.session_id
                WHERE r.order_id=o.id OR r.order_id IS NULL),
            events AS (
              SELECT h.occurred_at AS happened_at, 'Preparation' AS category, h.action AS action,
                a.username AS actor, a.staff_role AS role, i.dish AS subject,
                h.previous_status AS before_state, h.next_status AS after_state,
                CASE WHEN previous.username IS DISTINCT FROM next.username
                    THEN coalesce(previous.username,'Unassigned') || ' to ' || coalesce(next.username,'Unassigned') END AS assignment, NULL::int AS quantity,
                NULL::text AS detail, h.item_version AS version
              FROM item_preparation_history h JOIN items i ON i.id=h.item_id
                LEFT JOIN staff_account a ON a.id=h.actor_staff_id
                LEFT JOIN staff_account previous ON previous.id=h.previous_chef_id
                LEFT JOIN staff_account next ON next.id=h.next_chef_id
              WHERE h.action<>'HANDOFF'
              UNION ALL
              SELECT e.occurred_at,CASE WHEN e.action='HANDOFF' THEN 'Handoff' ELSE 'Preparation' END,
                e.action,a.username,a.staff_role,i.dish,
                CASE e.action WHEN 'HANDOFF' THEN 'READY' WHEN 'CLAIMED' THEN 'UNCLAIMED' WHEN 'STARTED' THEN 'CLAIMED'
                    WHEN 'READY' THEN 'PREPARING' WHEN 'RELEASED' THEN 'CLAIMED' END,
                CASE e.action WHEN 'HANDOFF' THEN CASE i.mode WHEN 'DINE_IN' THEN 'SERVED' ELSE 'COLLECTED' END
                    WHEN 'CLAIMED' THEN 'CLAIMED' WHEN 'STARTED' THEN 'PREPARING'
                    WHEN 'READY' THEN 'READY' WHEN 'RELEASED' THEN 'UNCLAIMED' END,
                CASE WHEN previous.username IS DISTINCT FROM next.username
                    THEN coalesce(previous.username,'Unassigned') || ' to ' || coalesce(next.username,'Unassigned') END,e.quantity,NULL,e.item_version
              FROM order_item_allocation_event e JOIN order_item_allocation w ON w.id=e.allocation_id
                JOIN items i ON i.id=w.item_id LEFT JOIN staff_account a ON a.id=e.actor_staff_id
                LEFT JOIN staff_account previous ON previous.id=e.previous_chef_id
                LEFT JOIN staff_account next ON next.id=e.next_chef_id
              UNION ALL
              SELECT h.occurred_at,'Handoff','HANDOFF',a.username,a.staff_role,i.dish,
                h.previous_status,h.next_status,NULL,h.quantity,NULL,h.item_version
              FROM item_preparation_history h JOIN items i ON i.id=h.item_id
                LEFT JOIN staff_account a ON a.id=h.actor_staff_id
              WHERE h.action='HANDOFF'
              UNION ALL
              SELECT h.reviewed_at,'Allergy review',h.decision,a.username,a.staff_role,i.dish,
                'PENDING ALLERGY REVIEW',CASE h.decision WHEN 'APPROVE' THEN 'APPROVED FOR PREPARATION' ELSE 'DECLINED' END,
                NULL,h.affected_quantity,CASE WHEN :manager THEN h.reason END,h.resulting_version
              FROM order_item_allergy_review h JOIN items i ON i.id=h.item_id LEFT JOIN staff_account a ON a.id=h.reviewer_staff_id
              UNION ALL
              SELECT x.rejected_at,'Takeaway rejection','UNAVAILABLE',a.username,a.staff_role,i.dish,
                'RECEIVED','CANCELLED',NULL,(line.pricing->>'quantity')::int,CASE WHEN :manager THEN x.reason END,x.item_version
              FROM takeaway_item_rejection x JOIN items i ON i.id=x.item_id
                JOIN accepted_order_item line ON line.id=i.id LEFT JOIN staff_account a ON a.id=x.chef_id
              UNION ALL
              SELECT h.completed_at,'Handoff',h.status,a.username,h.actor_role,NULL,h.previous_status,h.status,
                NULL,NULL,NULL,h.version
              FROM order_handoff h JOIN selected o ON o.id=h.order_id LEFT JOIN staff_account a ON a.id=h.actor_staff_id
              UNION ALL
              SELECT h.changed_at,'Priority',h.marker,coalesce(h.manager_username,a.username),
                CASE WHEN h.manager_username IS NOT NULL THEN 'MANAGER' ELSE a.staff_role END,
                NULL,CASE h.previous_enabled WHEN true THEN 'ON' WHEN false THEN 'OFF' END,
                CASE h.enabled WHEN true THEN 'ON' ELSE 'OFF' END,
                NULL,NULL,CASE WHEN :manager THEN h.reason END,h.version
              FROM order_priority_audit h JOIN selected o ON o.id=h.order_id
                LEFT JOIN staff_account a ON a.id=h.actor_staff_id
              UNION ALL
              SELECT h.occurred_at,'Assistance',coalesce(h.concern_action,h.to_status),a.username,a.staff_role,
                r.type, h.from_status,h.to_status,NULL,NULL,NULL,h.version
              FROM assistance_transition h JOIN requests r ON r.id=h.request_id LEFT JOIN staff_account a ON a.id=h.actor_staff_id
              UNION ALL
              SELECT h.occurred_at,'Assistance','REASSIGNED',a.username,a.staff_role,r.type,NULL,NULL,
                coalesce(previous.username,'Unassigned') || ' to ' || next.username,NULL,NULL,h.version
              FROM assistance_reassignment h JOIN requests r ON r.id=h.request_id
                JOIN staff_account a ON a.id=h.supervisor_id
                LEFT JOIN staff_account previous ON previous.id=h.previous_waiter_id
                JOIN staff_account next ON next.id=h.waiter_id
              UNION ALL
              SELECT c.collected_at,'Cash','COLLECTED',c.collector_name,c.collector_role,'Visit payment',
                'AWAITING COLLECTION',CASE WHEN p.status='SUCCEEDED' THEN 'SUCCEEDED' ELSE 'PENDING' END,NULL,NULL,
                'Received KSh ' || (c.received_minor::numeric/100)::numeric(18,2)
                  || ' | Change KSh ' || (c.change_minor::numeric/100)::numeric(18,2),c.payment_version
              FROM cash_collection c JOIN payment_attempt p ON p.id=c.payment_id JOIN selected o ON o.session_id=p.session_id
                WHERE :manager
              UNION ALL
              SELECT r.verified_at,'Cash','VERIFIED',h.manager_username,'MANAGER','Visit payment',
                'PENDING','SUCCEEDED',NULL,NULL,NULL,h.version
              FROM payment_audit h JOIN payment_receipt r ON r.payment_id=h.payment_id
                JOIN payment_attempt p ON p.id=h.payment_id JOIN selected o ON o.session_id=p.session_id
                WHERE :manager AND h.event='CASH_CONFIRMED'
              UNION ALL
              SELECT h.reviewed_at,'Cash','REVIEWED',h.manager_username,'MANAGER','Visit payment',
                'SUCCEEDED','SUCCEEDED',NULL,NULL,NULL,p.version
              FROM cash_payment_review h JOIN payment_attempt p ON p.id=h.payment_id
                JOIN selected o ON o.session_id=p.session_id
                WHERE :manager
            )
            SELECT * FROM events ORDER BY happened_at DESC, category, version DESC, action, subject, actor LIMIT 201
            """;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ObjectNode read(UUID id, UUID restaurant) {
        boolean manager = restaurant == null;
        var order = jdbc.sql("""
                SELECT '#' || o.sequence AS number, coalesce('Table ' || s.table_number, s.pickup_reference) AS destination,
                    o.accepted_at, o.delay_at
                FROM accepted_order o JOIN dining_session s ON s.id=o.session_id
                WHERE o.id=:id AND (:manager OR s.restaurant_id=CAST(:restaurant AS uuid))
                """).param("id", id).param("manager", manager).param("restaurant", restaurant).query((row, index) ->
                        object().put("orderNumber",row.getString("number")).put("destination",row.getString("destination"))
                        .put("acceptedAt", date(row.getObject("accepted_at",OffsetDateTime.class)))
                        .put("delayAt", date(row.getObject("delay_at",OffsetDateTime.class))))
                .optional().orElseThrow(OrderingProblem::missing);
        var events = jdbc.sql(OPERATIONS).param("id", id).param("manager", manager).query((row, index) ->
                object().put("at",date(row.getObject("happened_at", OffsetDateTime.class)))
                .put("category",row.getString("category")).put("action",row.getString("action"))
                .put("actor",row.getString("actor")).put("role",row.getString("role"))
                .put("subject",row.getString("subject")).put("before",row.getString("before_state"))
                .put("after",row.getString("after_state")).put("assignment",row.getString("assignment"))
                .put("quantity",row.getObject("quantity", Integer.class)).put("detail",row.getString("detail"))
                .put("version",row.getLong("version"))).list();
        var packaging = jdbc.sql("""
                SELECT pricing->>'name' AS name, (pricing->>'quantity')::int AS quantity,
                    coalesce((pricing->>'packagedQuantity')::int, 0) AS packed, preparation_status
                FROM accepted_order_item WHERE order_id=:id ORDER BY position
                """).param("id", id).query((row, index) -> object().put("dish", row.getString("name"))
                        .put("quantity", row.getInt("quantity")).put("packagedQuantity", row.getInt("packed"))
                        .put("status", row.getString("preparation_status"))).list();
        if (packaging.stream().anyMatch(line -> line.path("packagedQuantity").asInt() > 0)) {
            packaging.forEach(order.putArray("packaging")::add);
        }
        var displayed = order.put("truncated", events.size()>200).putArray("events");
        events.stream().limit(200).forEach(displayed::add);
        return order;
    }

    private static String date(OffsetDateTime value) { return value == null ? null : value.toInstant().toString(); }
}
