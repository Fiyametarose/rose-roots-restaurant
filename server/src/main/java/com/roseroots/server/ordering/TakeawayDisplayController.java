package com.roseroots.server.ordering;

import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("catalog")
class TakeawayDisplayController {
    static final String PATH = "/api/v1/takeaway-display";
    private final JdbcClient jdbc;

    TakeawayDisplayController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    record Pickup(String reference, boolean ready) {}
    record Display(List<String> preparing, List<String> ready) {}

    @GetMapping(PATH)
    ResponseEntity<Display> display() {
        var active = jdbc.sql("""
                SELECT s.pickup_reference, o.status='READY' AS ready
                FROM takeaway_checkout c
                JOIN dining_session s ON s.id=c.session_id
                JOIN accepted_order o ON o.id=c.accepted_order_id AND o.session_id=s.id
                JOIN payment_attempt p ON p.id=c.payment_id AND p.session_id=s.id AND p.status='SUCCEEDED'
                JOIN payment_receipt r ON r.payment_id=p.id AND r.session_id=s.id
                WHERE s.mode='TAKEAWAY' AND s.takeaway_payment_first
                    AND o.status IN ('RECEIVED','PREPARING','READY')
                    AND s.pickup_reference ~ '^P-[0-9]{3,19}$'
                ORDER BY o.accepted_at,o.sequence
                """).query((row, i) -> new Pickup(row.getString(1), row.getBoolean(2))).list();
        var result = new Display(
                active.stream().filter(pickup -> !pickup.ready()).map(Pickup::reference).toList(),
                active.stream().filter(Pickup::ready).map(Pickup::reference).toList());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }
}