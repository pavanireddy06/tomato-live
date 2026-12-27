package com.tomato.live.orders;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.auth.Actor;
import com.tomato.live.common.ApiException;
import com.tomato.live.common.OrderEvents;
import com.tomato.live.common.Point;
import com.tomato.live.common.Tx;
import com.tomato.live.dispatch.JobQueue;
import com.tomato.live.tracking.TrackingHub;
import com.tomato.live.tracking.TrackingService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OrderService {
    public record CreateResult(OrderView order, boolean created) {}

    private static final BigDecimal MAX_TOTAL = new BigDecimal("1000000");
    private static final Set<String> STATUSES = Set.of("PLACED", "ACCEPTED", "READY", "PICKED_UP", "DELIVERED", "CANCELLED");
    private static final String COLS = "id, customer_id, restaurant_id, rider_id, status, payment_status, total, "
            + "items::text as items_json, pickup_lat, pickup_lng, dropoff_lat, dropoff_lng, "
            + "created_at, updated_at, ready_at, assigned_at";

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final JobQueue queue;
    private final OrderEvents events;
    private final TrackingService tracking;
    private final TrackingHub hub;

    public OrderService(JdbcTemplate jdbc, ObjectMapper mapper, JobQueue queue, OrderEvents events,
                        TrackingService tracking, TrackingHub hub) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.queue = queue;
        this.events = events;
        this.tracking = tracking;
        this.hub = hub;
    }

    // ------------------------------------------------------------------ create (idempotent)

    @Transactional
    public CreateResult create(Actor customer, JsonNode body, String idemKey) {
        if (body == null || !body.isObject()) throw ApiException.badRequest("Body must be a JSON object");
        if (idemKey != null && (idemKey.isBlank() || idemKey.length() > 255)) {
            throw ApiException.badRequest("Idempotency-Key must be 1 to 255 characters");
        }

        JsonNode rn = first(body, "restaurant_id", "restaurantId");
        if (rn == null || !rn.isTextual()) throw ApiException.badRequest("restaurant_id is required");
        UUID restaurantId = parseUuid(rn.asText(), "restaurant_id");
        List<Map<String, Object>> restaurant = jdbc.queryForList(
                "select lat, lng from actors where id = ? and role = 'restaurant'", restaurantId);
        if (restaurant.isEmpty()) throw ApiException.badRequest("restaurant_id does not match a restaurant");
        if (restaurant.get(0).get("lat") == null) throw ApiException.badRequest("restaurant has no location");
        Point pickup = new Point(((Number) restaurant.get(0).get("lat")).doubleValue(),
                ((Number) restaurant.get(0).get("lng")).doubleValue());

        List<Map<String, Object>> items = new ArrayList<>();
        BigDecimal total = null;
        JsonNode itemsNode = body.get("items");
        if (itemsNode != null && !itemsNode.isNull()) {
            if (!itemsNode.isArray() || itemsNode.size() > 100) throw ApiException.badRequest("items must be an array of at most 100 entries");
            BigDecimal sum = BigDecimal.ZERO;
            boolean allPriced = itemsNode.size() > 0;
            for (JsonNode it : itemsNode) {
                if (!it.isObject()) throw ApiException.badRequest("each item must be an object");
                JsonNode q = first(it, "quantity", "qty");
                int qty = q == null ? 1 : q.asInt(-1);
                if (qty < 1 || qty > 100) throw ApiException.badRequest("item quantity must be between 1 and 100");
                JsonNode p = first(it, "price", "unit_price", "unitPrice");
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", it.path("name").asText(it.path("item_id").asText("")));
                m.put("quantity", qty);
                if (p != null && p.isNumber() && p.decimalValue().signum() >= 0) {
                    m.put("price", p.decimalValue());
                    sum = sum.add(p.decimalValue().multiply(BigDecimal.valueOf(qty)));
                } else {
                    allPriced = false;
                }
                items.add(m);
            }
            if (allPriced) total = sum;
        }
        if (total == null) {
            JsonNode t = first(body, "total", "amount");
            if (t != null && t.isNumber()) total = t.decimalValue();
        }
        if (total == null || total.signum() <= 0 || total.compareTo(MAX_TOTAL) > 0) {
            throw ApiException.badRequest("Provide items with prices, or a positive total");
        }
        total = total.setScale(2, RoundingMode.HALF_UP);

        Point dropoff = resolveDropoff(body, customer);

        String itemsJson;
        try {
            itemsJson = mapper.writeValueAsString(items);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        String hash = sha256(body.toString());
        UUID id = UUID.randomUUID();

        // ON CONFLICT makes concurrent duplicates safe: the loser gets no row back and reads the winner's order.
        List<UUID> inserted = jdbc.query("""
                insert into orders(id, customer_id, restaurant_id, status, payment_status, total, items,
                                   pickup_lat, pickup_lng, dropoff_lat, dropoff_lng, idempotency_key, request_hash)
                values (?, ?, ?, 'PLACED', 'PENDING', ?, ?::jsonb, ?, ?, ?, ?, ?, ?)
                on conflict (customer_id, idempotency_key) do nothing
                returning id
                """, (rs, n) -> rs.getObject("id", UUID.class),
                id, customer.id(), restaurantId, total, itemsJson,
                pickup.lat(), pickup.lng(), dropoff.lat(), dropoff.lng(), idemKey, hash);

        if (inserted.isEmpty()) {
            List<Map<String, Object>> existing = jdbc.queryForList(
                    "select id, request_hash from orders where customer_id = ? and idempotency_key = ?", customer.id(), idemKey);
            if (existing.isEmpty()) throw ApiException.conflict("CONFLICT", "Could not create order, please retry");
            if (!hash.equals(existing.get(0).get("request_hash"))) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "IDEMPOTENCY_KEY_REUSED",
                        "This Idempotency-Key was already used with a different request body");
            }
            UUID existingId = (UUID) existing.get(0).get("id");
            return new CreateResult(find(existingId).orElseThrow().withTracking(tracking.snapshot(existingId)), false);
        }

        events.record(id, "ORDER_PLACED", Map.of("total", total));
        return new CreateResult(find(id).orElseThrow().withTracking(tracking.snapshot(id)), true);
    }

    private Point resolveDropoff(JsonNode body, Actor customer) {
        for (String key : List.of("delivery_location", "deliveryLocation", "delivery", "dropoff", "location")) {
            Point p = readPoint(body.get(key));
            if (p != null) return p;
        }
        Point top = readPoint(body);
        if (top != null) return top;
        JsonNode la = first(body, "delivery_lat", "deliveryLat");
        JsonNode lo = first(body, "delivery_lng", "deliveryLng");
        if (la != null && lo != null && la.isNumber() && lo.isNumber()) return new Point(la.asDouble(), lo.asDouble());

        List<Map<String, Object>> me = jdbc.queryForList("select lat, lng from actors where id = ?", customer.id());
        if (!me.isEmpty() && me.get(0).get("lat") != null) {
            return new Point(((Number) me.get(0).get("lat")).doubleValue(), ((Number) me.get(0).get("lng")).doubleValue());
        }
        throw ApiException.badRequest("delivery_location {lat, lng} is required");
    }

    private static Point readPoint(JsonNode n) {
        if (n == null || !n.isObject()) return null;
        JsonNode la = first(n, "lat", "latitude");
        JsonNode lo = first(n, "lng", "lon", "longitude");
        if (la == null || lo == null || !la.isNumber() || !lo.isNumber()) return null;
        double lat = la.asDouble();
        double lng = lo.asDouble();
        if (lat < -90 || lat > 90 || lng < -180 || lng > 180) throw ApiException.badRequest("Coordinates out of range");
        return new Point(lat, lng);
    }

    // ------------------------------------------------------------------ status transitions

    @Transactional
    public OrderView updateStatus(Actor actor, UUID id, String rawStatus, String reason) {
        String to = rawStatus == null ? "" : rawStatus.trim().toUpperCase();
        if (!STATUSES.contains(to)) throw ApiException.badRequest("Unknown status '" + rawStatus + "'");

        // The row lock serialises every writer of this order (status API, payment webhook, dispatch, accept).
        OrderView o = jdbc.query("select " + COLS + " from orders where id = ? for update", this::map, id)
                .stream().findFirst().orElseThrow(() -> ApiException.notFound("Order not found"));
        assertCanView(actor, o);

        String from = o.status();
        if (from.equals(to)) return o.withTracking(tracking.snapshot(id)); // idempotent re-post

        authorizeTransition(actor, o, to);
        if (!OrderStateMachine.canTransition(from, to)) {
            throw new ApiException(HttpStatus.CONFLICT, "ILLEGAL_TRANSITION",
                    "Cannot move order from " + from + " to " + to,
                    Map.of("from", from, "to", to, "allowed", OrderStateMachine.allowedFrom(from)));
        }
        if ("ACCEPTED".equals(to) && !"PAID".equals(o.paymentStatus())) {
            throw ApiException.conflict("PAYMENT_REQUIRED", "An order is accepted only after its payment succeeds");
        }
        if ("CANCELLED".equals(to) && actor.is("customer") && !Set.of("PLACED", "ACCEPTED").contains(from)) {
            throw ApiException.conflict("CANCELLATION_NOT_ALLOWED", "Customers can only cancel before the food is ready");
        }
        if ("PICKED_UP".equals(to) && o.riderId() == null) {
            throw ApiException.conflict("NO_RIDER_ASSIGNED", "No rider has been assigned to this order");
        }

        String col = switch (to) {
            case "ACCEPTED" -> "accepted_at";
            case "READY" -> "ready_at";
            case "PICKED_UP" -> "picked_up_at";
            case "DELIVERED" -> "delivered_at";
            default -> "cancelled_at";
        };
        int changed = jdbc.update("update orders set status = ?, " + col + " = now(), updated_at = now() where id = ? and status = ?",
                to, id, from);
        if (changed == 0) throw ApiException.conflict("CONFLICT", "Order changed concurrently, please retry");

        if ("READY".equals(to)) {
            queue.dispatch(id); // dispatch runs on the worker, never in this request
        }
        if (OrderStateMachine.isTerminal(to)) {
            if (o.riderId() != null) {
                jdbc.update("update riders set active_load = greatest(active_load - 1, 0) where id = ?", o.riderId());
            }
            if ("CANCELLED".equals(to)) {
                jdbc.update("update offers set status = 'CANCELLED', responded_at = now() where order_id = ? and status = 'PENDING'", id);
                jdbc.update("update orders set payment_status = 'REFUND_PENDING' where id = ? and payment_status = 'PAID'", id);
            }
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("from", from);
        data.put("by", actor.id().toString());
        data.put("role", actor.role());
        if (reason != null && !reason.isBlank()) data.put("reason", reason);
        events.record(id, "STATUS_" + to, data);

        boolean terminal = OrderStateMachine.isTerminal(to);
        Tx.afterCommit(() -> {
            hub.publish(id, "status", tracking.snapshot(id));
            if (terminal) hub.close(id);
        });
        return find(id).orElseThrow().withTracking(tracking.snapshot(id));
    }

    private void authorizeTransition(Actor a, OrderView o, String to) {
        if (a.isAdmin()) return;
        boolean ok = switch (to) {
            case "ACCEPTED", "READY" -> a.is("restaurant") && a.id().equals(o.restaurantId());
            case "PICKED_UP", "DELIVERED" -> a.is("rider") && a.id().equals(o.riderId());
            case "CANCELLED" -> (a.is("customer") && a.id().equals(o.customerId()))
                    || (a.is("restaurant") && a.id().equals(o.restaurantId()));
            default -> false;
        };
        if (!ok) throw ApiException.forbidden("Your role may not move this order to " + to);
    }

    // ------------------------------------------------------------------ reads

    public OrderView get(Actor actor, UUID id) {
        OrderView o = find(id).orElseThrow(() -> ApiException.notFound("Order not found"));
        assertCanView(actor, o);
        return o.withTracking(tracking.snapshot(id));
    }

    public List<OrderView> list(Actor actor) {
        String where;
        Object[] args;
        switch (actor.role()) {
            case "customer" -> { where = "customer_id = ?"; args = new Object[] {actor.id()}; }
            case "restaurant" -> { where = "restaurant_id = ?"; args = new Object[] {actor.id()}; }
            case "rider" -> { where = "rider_id = ?"; args = new Object[] {actor.id()}; }
            default -> { where = "true"; args = new Object[] {}; }
        }
        return jdbc.query("select " + COLS + " from orders where " + where + " order by created_at desc limit 100", this::map, args);
    }

    public void assertCanView(Actor actor, UUID id) {
        assertCanView(actor, find(id).orElseThrow(() -> ApiException.notFound("Order not found")));
    }

    public void assertCanView(Actor a, OrderView o) {
        if (a.isAdmin()) return;
        boolean ok = switch (a.role()) {
            case "customer" -> a.id().equals(o.customerId());
            case "restaurant" -> a.id().equals(o.restaurantId());
            case "rider" -> a.id().equals(o.riderId());
            default -> false;
        };
        if (!ok) throw ApiException.forbidden("You do not have access to this order");
    }

    public Optional<OrderView> find(UUID id) {
        return jdbc.query("select " + COLS + " from orders where id = ?", this::map, id).stream().findFirst();
    }

    // ------------------------------------------------------------------ helpers

    private OrderView map(ResultSet rs, int rowNum) throws SQLException {
        return new OrderView(
                rs.getObject("id", UUID.class),
                rs.getString("status"),
                rs.getBigDecimal("total"),
                rs.getString("payment_status"),
                rs.getObject("customer_id", UUID.class),
                rs.getObject("restaurant_id", UUID.class),
                rs.getObject("rider_id", UUID.class),
                parseItems(rs.getString("items_json")),
                new Point(rs.getDouble("pickup_lat"), rs.getDouble("pickup_lng")),
                new Point(rs.getDouble("dropoff_lat"), rs.getDouble("dropoff_lng")),
                instant(rs.getTimestamp("created_at")),
                instant(rs.getTimestamp("updated_at")),
                instant(rs.getTimestamp("ready_at")),
                instant(rs.getTimestamp("assigned_at")),
                null);
    }

    private List<Map<String, Object>> parseItems(String json) {
        try {
            return mapper.readValue(json, new TypeReference<List<Map<String, Object>>>() {});
        } catch (JsonProcessingException e) {
            return List.of();
        }
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    private static JsonNode first(JsonNode n, String... names) {
        for (String s : names) {
            JsonNode v = n.get(s);
            if (v != null && !v.isNull()) return v;
        }
        return null;
    }

    private static UUID parseUuid(String s, String field) {
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(field + " must be a UUID");
        }
    }

    private static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
