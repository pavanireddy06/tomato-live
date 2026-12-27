package com.tomato.live.orders;

import com.tomato.live.auth.RequireRole;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = "Admin")
public class AdminController {
    private final JdbcTemplate jdbc;

    public AdminController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/api/admin/invariants")
    @RequireRole("admin")
    @Operation(summary = "Self-check used by the simulator",
            description = "All three counters must be 0: orders with more than one accepted offer, riders above "
                    + "capacity, and riders whose active_load differs from their real active orders.")
    public Map<String, Object> invariants() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("double_assigned_orders", jdbc.queryForObject("""
                select count(*) from (select order_id from offers where status = 'ACCEPTED'
                                      group by order_id having count(*) > 1) x
                """, Long.class));
        out.put("over_capacity_riders", jdbc.queryForObject(
                "select count(*) from riders where active_load > capacity", Long.class));
        out.put("load_mismatch_riders", jdbc.queryForObject("""
                select count(*) from riders r where r.active_load <>
                  (select count(*) from orders o where o.rider_id = r.id and o.status in ('READY', 'PICKED_UP'))
                """, Long.class));
        List<Map<String, Object>> byStatus = jdbc.queryForList("select status, count(*) as count from orders group by status");
        out.put("orders_by_status", byStatus);
        return out;
    }
}
