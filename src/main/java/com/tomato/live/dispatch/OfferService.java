package com.tomato.live.dispatch;

import com.tomato.live.auth.Actor;
import com.tomato.live.common.ApiException;
import com.tomato.live.common.OrderEvents;
import com.tomato.live.common.Point;
import com.tomato.live.tracking.TrackingService;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** Rider-facing side of dispatch: list, accept and reject offers. */
@Service
public class OfferService {
    public record OfferView(UUID offerId, UUID orderId, Instant expiresAt, Double distanceKm, Point pickup, Point dropoff) {}

    public record OffersResponse(List<OfferView> offers) {}

    public record AcceptView(UUID orderId, UUID offerId, String status) {}

    private record Outcome(boolean ok, boolean fresh, int http, String code, String message, UUID orderId) {
        static Outcome ok(UUID orderId, boolean fresh) { return new Outcome(true, fresh, 200, null, null, orderId); }
        static Outcome fail(int http, String code, String message) { return new Outcome(false, false, http, code, message, null); }
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final JobQueue queue;
    private final OrderEvents events;
    private final TrackingService tracking;

    public OfferService(JdbcTemplate jdbc, TransactionTemplate tx, JobQueue queue, OrderEvents events, TrackingService tracking) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.queue = queue;
        this.events = events;
        this.tracking = tracking;
    }

    public OffersResponse list(Actor actor, UUID riderId) {
        assertSelfOrAdmin(actor, riderId);
        List<OfferView> offers = jdbc.query("""
                select o.id as offer_id, o.order_id, o.expires_at, o.distance_km,
                       ord.pickup_lat, ord.pickup_lng, ord.dropoff_lat, ord.dropoff_lng
                from offers o join orders ord on ord.id = o.order_id
                where o.rider_id = ? and o.status = 'PENDING' and o.expires_at > clock_timestamp()
                order by o.created_at
                """, (rs, n) -> new OfferView(
                rs.getObject("offer_id", UUID.class),
                rs.getObject("order_id", UUID.class),
                rs.getTimestamp("expires_at").toInstant(),
                rs.getDouble("distance_km"),
                new Point(rs.getDouble("pickup_lat"), rs.getDouble("pickup_lng")),
                new Point(rs.getDouble("dropoff_lat"), rs.getDouble("dropoff_lng"))), riderId);
        return new OffersResponse(offers);
    }

    /**
     * Accept = one transaction of guarded updates. Lock order is always order row, then offer row, then rider row,
     * the same order cancel and dispatch use, so these paths cannot deadlock each other.
     */
    public AcceptView accept(Actor actor, UUID riderId, UUID offerId) {
        assertSelfOrAdmin(actor, riderId);
        Outcome out = tx.execute(status -> doAccept(riderId, offerId));
        if (out == null || !out.ok()) {
            throw new ApiException(HttpStatus.valueOf(out == null ? 500 : out.http()),
                    out == null ? "INTERNAL_ERROR" : out.code(), out == null ? "accept failed" : out.message());
        }
        if (out.fresh()) tracking.publishSnapshot(out.orderId(), "rider_assigned");
        return new AcceptView(out.orderId(), offerId, "ACCEPTED");
    }

    private Outcome doAccept(UUID riderId, UUID offerId) {
        List<Map<String, Object>> peek = jdbc.queryForList("select order_id from offers where id = ?", offerId);
        if (peek.isEmpty()) return Outcome.fail(404, "OFFER_NOT_FOUND", "Offer not found");
        UUID orderId = (UUID) peek.get(0).get("order_id");

        jdbc.queryForList("select id from orders where id = ? for update", orderId); // 1. order lock

        // 2. offer lock; clock_timestamp() because now() is the transaction start and we may have waited for the locks
        List<Map<String, Object>> rows = jdbc.queryForList("""
                select rider_id, status, expires_at > clock_timestamp() as live from offers where id = ? for update
                """, offerId);
        Map<String, Object> offer = rows.get(0);
        if (!riderId.equals(offer.get("rider_id"))) return Outcome.fail(403, "OFFER_NOT_YOURS", "This offer belongs to another rider");

        String st = (String) offer.get("status");
        if ("ACCEPTED".equals(st)) return Outcome.ok(orderId, false); // idempotent retry of a successful accept
        if (!"PENDING".equals(st)) {
            return Outcome.fail(409, "OFFER_" + st, "Offer is no longer available (" + st.toLowerCase() + ")");
        }
        if (!Boolean.TRUE.equals(offer.get("live"))) {
            jdbc.update("update offers set status = 'EXPIRED', responded_at = now() where id = ? and status = 'PENDING'", offerId);
            events.record(orderId, "OFFER_EXPIRED", Map.of("offer_id", offerId.toString(), "late_accept_by", riderId.toString()));
            queue.dispatch(orderId);
            return Outcome.fail(409, "OFFER_EXPIRED", "The 30 second window to accept this offer has passed");
        }

        // 3. capacity: the WHERE clause is the guard (plus the table CHECK constraint behind it)
        int reserved = jdbc.update("update riders set active_load = active_load + 1 where id = ? and active_load < capacity", riderId);
        if (reserved == 0) {
            jdbc.update("update offers set status = 'REJECTED', responded_at = now() where id = ?", offerId);
            queue.dispatch(orderId);
            return Outcome.fail(409, "RIDER_AT_CAPACITY", "You are already carrying the maximum number of orders");
        }

        // 4. bind the order only if it is still unassigned and READY
        int bound = jdbc.update("update orders set rider_id = ?, assigned_at = now(), updated_at = now() where id = ? and rider_id is null and status = 'READY'",
                riderId, orderId);
        if (bound == 0) {
            jdbc.update("update riders set active_load = active_load - 1 where id = ?", riderId);
            jdbc.update("update offers set status = 'CANCELLED', responded_at = now() where id = ?", offerId);
            return Outcome.fail(409, "ORDER_UNAVAILABLE", "The order was cancelled or already assigned");
        }
        jdbc.update("update offers set status = 'ACCEPTED', responded_at = now() where id = ?", offerId);
        events.record(orderId, "RIDER_ASSIGNED", Map.of("rider_id", riderId.toString(), "offer_id", offerId.toString()));
        return Outcome.ok(orderId, true);
    }

    public Map<String, Object> reject(Actor actor, UUID riderId, UUID offerId) {
        assertSelfOrAdmin(actor, riderId);
        List<UUID> orders = jdbc.query("""
                update offers set status = 'REJECTED', responded_at = now()
                where id = ? and rider_id = ? and status = 'PENDING' returning order_id
                """, (rs, n) -> rs.getObject("order_id", UUID.class), offerId, riderId);
        if (orders.isEmpty()) throw ApiException.conflict("OFFER_NOT_PENDING", "Offer is not pending for this rider");
        queue.dispatch(orders.get(0));
        return Map.of("offer_id", offerId, "status", "REJECTED");
    }

    private static void assertSelfOrAdmin(Actor actor, UUID riderId) {
        if (!actor.isAdmin() && !actor.id().equals(riderId)) throw ApiException.forbidden("You can only act as yourself");
    }
}
