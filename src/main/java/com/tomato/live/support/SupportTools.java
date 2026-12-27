package com.tomato.live.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tomato.live.auth.Actor;
import com.tomato.live.config.AppProps;
import com.tomato.live.tracking.Snapshot;
import com.tomato.live.tracking.TrackingService;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * The only way the assistant can learn anything about an order. Every tool reads the database and is scoped to the
 * caller: customers see their own orders, admins see all. A foreign or unknown id yields {"error": ...}.
 */
@Component
public class SupportTools {
    private final JdbcTemplate jdbc;
    private final TrackingService tracking;
    private final DelayClassifier classifier;
    private final ObjectMapper mapper;
    private final long offlineSeconds;

    public SupportTools(JdbcTemplate jdbc, TrackingService tracking, DelayClassifier classifier, ObjectMapper mapper, AppProps props) {
        this.jdbc = jdbc;
        this.tracking = tracking;
        this.classifier = classifier;
        this.mapper = mapper;
        this.offlineSeconds = props.riderOfflineSeconds();
    }

    public ArrayNode definitions() {
        ArrayNode tools = mapper.createArrayNode();
        tools.add(tool("list_my_orders", "List the caller's most recent orders (id, status, placed time). Use when no order id is known.", false));
        tools.add(tool("get_order_status", "Get the current status, payment status and milestone timestamps of one order.", true));
        tools.add(tool("get_rider_tracking", "Get the rider's last known location, whether the rider is online, and the current ETA for one order.", true));
        tools.add(tool("get_delay_analysis", "Classify whether an order is delayed and why, with evidence from its timeline.", true));
        return tools;
    }

    private ObjectNode tool(String name, String description, boolean needsOrderId) {
        ObjectNode t = mapper.createObjectNode();
        t.put("name", name);
        t.put("description", description);
        ObjectNode schema = t.putObject("input_schema");
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        if (needsOrderId) {
            props.putObject("order_id").put("type", "string").put("description", "The order UUID");
            schema.putArray("required").add("order_id");
        }
        return t;
    }

    public Map<String, Object> run(Actor actor, String name, JsonNode input) {
        try {
            return switch (name) {
                case "list_my_orders" -> listMyOrders(actor);
                case "get_order_status" -> withOrder(actor, input, this::orderStatus);
                case "get_rider_tracking" -> withOrder(actor, input, this::riderTracking);
                case "get_delay_analysis" -> withOrder(actor, input, this::delayAnalysis);
                default -> error("unknown_tool");
            };
        } catch (RuntimeException e) {
            return error("tool_failed");
        }
    }

    public UUID latestOrderId(Actor actor) {
        if (!actor.is("customer")) return null;
        List<UUID> ids = jdbc.query("""
                select id from orders where customer_id = ?
                order by (status not in ('DELIVERED', 'CANCELLED')) desc, created_at desc limit 1
                """, (rs, n) -> rs.getObject("id", UUID.class), actor.id());
        return ids.isEmpty() ? null : ids.get(0);
    }

    // ------------------------------------------------------------------ tools

    private Map<String, Object> listMyOrders(Actor actor) {
        if (!actor.is("customer")) return error("only_customers_have_order_lists");
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select id, status, created_at from orders where customer_id = ? order by created_at desc limit 5", actor.id());
        List<Map<String, Object>> orders = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("order_id", r.get("id"));
            m.put("status", r.get("status"));
            m.put("placed_at", iso(r.get("created_at")));
            orders.add(m);
        }
        return Map.of("orders", orders);
    }

    private Map<String, Object> orderStatus(UUID id) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                select o.status, o.payment_status, o.total, o.rider_id, o.created_at, o.accepted_at, o.ready_at,
                       o.assigned_at, o.picked_up_at, o.delivered_at, o.cancelled_at, a.name as restaurant_name
                from orders o join actors a on a.id = o.restaurant_id where o.id = ?
                """, id);
        if (rows.isEmpty()) return error("order_not_found");
        Map<String, Object> r = rows.get(0);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("order_id", id);
        m.put("status", r.get("status"));
        m.put("payment_status", r.get("payment_status"));
        m.put("total", r.get("total"));
        m.put("restaurant", r.get("restaurant_name"));
        m.put("rider_assigned", r.get("rider_id") != null);
        for (String k : List.of("created_at", "accepted_at", "ready_at", "assigned_at", "picked_up_at", "delivered_at", "cancelled_at")) {
            m.put(k, iso(r.get(k)));
        }
        return m;
    }

    private Map<String, Object> riderTracking(UUID id) {
        Snapshot s = tracking.snapshot(id);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("order_id", id);
        m.put("status", s.status());
        if (s.riderId() == null) {
            m.put("rider_assigned", false);
            return m;
        }
        m.put("rider_assigned", true);
        m.put("rider_online", s.riderOnline());
        m.put("rider_lat", s.riderLocation() == null ? null : s.riderLocation().lat());
        m.put("rider_lng", s.riderLocation() == null ? null : s.riderLocation().lng());
        m.put("rider_last_seen", s.riderLocationAt());
        m.put("eta_seconds", s.etaSeconds());
        m.put("eta_at", s.etaAt());
        return m;
    }

    private Map<String, Object> delayAnalysis(UUID id) {
        Map<String, Object> row = delayRow(id);
        if (row == null) return error("order_not_found");
        Map<String, Object> out = classifier.analyze(row, Instant.now(), offlineSeconds).asMap();
        out.put("order_id", id);
        return out;
    }

    /** Also used by the ops delay report. */
    Map<String, Object> delayRow(UUID id) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                select o.status, o.rider_id, o.created_at, o.accepted_at, o.ready_at, o.assigned_at, o.picked_up_at,
                       (select count(*) from offers x where x.order_id = o.id) as offers_tried,
                       (select l.updated_at from rider_locations l where l.rider_id = o.rider_id) as rider_seen
                from orders o where o.id = ?
                """, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    // ------------------------------------------------------------------ helpers

    private interface OrderTool { Map<String, Object> apply(UUID id); }

    private Map<String, Object> withOrder(Actor actor, JsonNode input, OrderTool tool) {
        UUID id;
        try {
            id = UUID.fromString(input.path("order_id").asText(""));
        } catch (IllegalArgumentException e) {
            return error("invalid_order_id");
        }
        if (!canAccess(actor, id)) return error("order_not_found"); // same answer for missing and foreign orders
        return tool.apply(id);
    }

    private boolean canAccess(Actor a, UUID orderId) {
        if (a.isAdmin()) return true;
        Integer n = jdbc.queryForObject("select count(*) from orders where id = ? and customer_id = ?", Integer.class, orderId, a.id());
        return n != null && n > 0;
    }

    private static Map<String, Object> error(String code) {
        return Map.of("error", code);
    }

    private static Object iso(Object ts) {
        return ts instanceof Timestamp t ? t.toInstant().toString() : null;
    }
}
