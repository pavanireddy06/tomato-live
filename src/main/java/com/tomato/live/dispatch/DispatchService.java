package com.tomato.live.dispatch;

import com.tomato.live.common.OrderEvents;
import com.tomato.live.config.AppProps;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Runs inside the job worker's transaction. Offers a READY order to the nearest eligible rider, one rider at a time.
 */
@Service
public class DispatchService {
    private static final Logger log = LoggerFactory.getLogger(DispatchService.class);

    // FOR UPDATE ... SKIP LOCKED: two dispatchers running in parallel can never pick the same rider row.
    // Pending offers count against capacity so we do not hand one rider more than they can accept.
    // A rider who already got an offer for this order in the last 2 minutes is skipped (cool-off, then retry allowed).
    private static final String CANDIDATE_SQL = """
            select r.id, haversine_km(l.lat, l.lng, ?, ?) as dist
            from riders r join rider_locations l on l.rider_id = r.id
            where l.updated_at > now() - make_interval(secs => ?)
              and haversine_km(l.lat, l.lng, ?, ?) <= ?
              and r.active_load + (select count(*) from offers p
                                   where p.rider_id = r.id and p.status = 'PENDING' and p.expires_at > now()) < r.capacity
              and not exists (select 1 from offers x
                              where x.order_id = ? and x.rider_id = r.id and x.created_at > now() - interval '120 seconds')
            order by dist, r.id
            limit 1
            for update of r skip locked
            """;

    private final JdbcTemplate jdbc;
    private final JobQueue queue;
    private final OrderEvents events;
    private final AppProps props;

    public DispatchService(JdbcTemplate jdbc, JobQueue queue, OrderEvents events, AppProps props) {
        this.jdbc = jdbc;
        this.queue = queue;
        this.events = events;
        this.props = props;
    }

    /** @return null when finished, or how long to wait before trying this order again. */
    public Duration dispatch(UUID orderId) {
        // Serialise all dispatch/accept/cancel work on this order.
        List<Map<String, Object>> rows = jdbc.queryForList("""
                select status, rider_id, pickup_lat, pickup_lng,
                       extract(epoch from (now() - coalesce(ready_at, created_at))) as waited
                from orders where id = ? for update
                """, orderId);
        if (rows.isEmpty()) return null;
        Map<String, Object> o = rows.get(0);
        if (!"READY".equals(o.get("status")) || o.get("rider_id") != null) return null;

        // Lazily expire a stale pending offer, then stop if a live one is still out (its expiry job will come back).
        jdbc.update("update offers set status = 'EXPIRED', responded_at = now() where order_id = ? and status = 'PENDING' and expires_at <= now()", orderId);
        Integer live = jdbc.queryForObject("select count(*) from offers where order_id = ? and status = 'PENDING'", Integer.class, orderId);
        if (live != null && live > 0) return null;

        double lat = ((Number) o.get("pickup_lat")).doubleValue();
        double lng = ((Number) o.get("pickup_lng")).doubleValue();
        List<Map<String, Object>> candidates = jdbc.queryForList(CANDIDATE_SQL,
                lat, lng, (double) props.riderOfflineSeconds(), lat, lng, props.dispatch().radiusKm(), orderId);

        if (candidates.isEmpty()) {
            double waited = ((Number) o.get("waited")).doubleValue();
            if (waited > props.dispatch().giveUpMinutes() * 60.0) {
                log.warn("Giving up dispatching order {}", orderId);
                events.record(orderId, "DISPATCH_GAVE_UP", Map.of());
                return null;
            }
            return Duration.ofSeconds(props.dispatch().retrySeconds());
        }

        UUID riderId = (UUID) candidates.get(0).get("id");
        double dist = ((Number) candidates.get(0).get("dist")).doubleValue();
        UUID offerId = UUID.randomUUID();
        Timestamp expires = jdbc.queryForObject("""
                insert into offers(id, order_id, rider_id, status, distance_km, expires_at)
                values (?, ?, ?, 'PENDING', ?, now() + make_interval(secs => ?))
                returning expires_at
                """, Timestamp.class, offerId, orderId, riderId, dist, (double) props.dispatch().offerTtlSeconds());
        queue.enqueue("EXPIRE_OFFER", Map.of("offer_id", offerId.toString(), "order_id", orderId.toString()), expires.toInstant());
        events.record(orderId, "OFFERED", Map.of("rider_id", riderId.toString(), "offer_id", offerId.toString(), "distance_km", dist));
        return null;
    }

    /** Offer timed out: expire it only if nobody accepted, then offer the order to the next rider. */
    public void expireOffer(UUID offerId) {
        List<UUID> orders = jdbc.query("""
                update offers set status = 'EXPIRED', responded_at = now()
                where id = ? and status = 'PENDING' and expires_at <= now()
                returning order_id
                """, (rs, n) -> rs.getObject("order_id", UUID.class), offerId);
        for (UUID orderId : orders) {
            events.record(orderId, "OFFER_EXPIRED", Map.of("offer_id", offerId.toString()));
            queue.dispatch(orderId);
        }
    }
}
