package com.tomato.live.tracking;

import com.tomato.live.common.ApiException;
import com.tomato.live.common.Point;
import com.tomato.live.config.AppProps;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class TrackingService {
    private final JdbcTemplate jdbc;
    private final EtaCalculator eta;
    private final TrackingHub hub;
    private final long offlineSeconds;

    public TrackingService(JdbcTemplate jdbc, EtaCalculator eta, TrackingHub hub, AppProps props) {
        this.jdbc = jdbc;
        this.eta = eta;
        this.hub = hub;
        this.offlineSeconds = props.riderOfflineSeconds();
    }

    /** Current status, rider position and ETA for one order, read fresh from the database. */
    public Snapshot snapshot(UUID orderId) {
        List<Snapshot> found = jdbc.query("""
                select o.status, o.rider_id, o.pickup_lat, o.pickup_lng, o.dropoff_lat, o.dropoff_lng,
                       l.lat as rlat, l.lng as rlng, l.updated_at as rts
                from orders o left join rider_locations l on l.rider_id = o.rider_id
                where o.id = ?
                """, (rs, n) -> {
            Double rlat = (Double) rs.getObject("rlat");
            Double rlng = (Double) rs.getObject("rlng");
            Timestamp ts = rs.getTimestamp("rts");
            Point rider = rlat == null || rlng == null ? null : new Point(rlat, rlng);
            Point pickup = new Point(rs.getDouble("pickup_lat"), rs.getDouble("pickup_lng"));
            Point dropoff = new Point(rs.getDouble("dropoff_lat"), rs.getDouble("dropoff_lng"));
            String status = rs.getString("status");
            Instant seen = ts == null ? null : ts.toInstant();
            boolean online = seen != null && Instant.now().minusSeconds(offlineSeconds).isBefore(seen);
            Long seconds = eta.seconds(status, rider, pickup, dropoff);
            return new Snapshot(orderId, status, rs.getObject("rider_id", UUID.class), rider, seen, online,
                    seconds, seconds == null ? null : Instant.now().plusSeconds(seconds));
        }, orderId);
        if (found.isEmpty()) throw ApiException.notFound("Order not found");
        return found.get(0);
    }

    /** Called on every rider ping: pushes the new position and a recomputed ETA to subscribed orders. */
    public void onRiderPing(UUID riderId, double lat, double lng) {
        if (!hub.hasSubscribers()) return; // nobody is watching: skip the lookup entirely
        List<Map<String, Object>> orders = jdbc.queryForList("""
                select id, status, pickup_lat, pickup_lng, dropoff_lat, dropoff_lng
                from orders where rider_id = ? and status in ('READY', 'PICKED_UP')
                """, riderId);
        Point rider = new Point(lat, lng);
        Instant now = Instant.now();
        for (Map<String, Object> o : orders) {
            UUID orderId = (UUID) o.get("id");
            if (!hub.isSubscribed(orderId)) continue;
            String status = (String) o.get("status");
            Point pickup = new Point(((Number) o.get("pickup_lat")).doubleValue(), ((Number) o.get("pickup_lng")).doubleValue());
            Point dropoff = new Point(((Number) o.get("dropoff_lat")).doubleValue(), ((Number) o.get("dropoff_lng")).doubleValue());
            Long seconds = eta.seconds(status, rider, pickup, dropoff);
            hub.publish(orderId, "location", new Snapshot(orderId, status, riderId, rider, now, true,
                    seconds, seconds == null ? null : now.plusSeconds(seconds)));
        }
    }

    /** Pushes a fresh snapshot under the given event name (for example rider_assigned). */
    public void publishSnapshot(UUID orderId, String event) {
        if (hub.isSubscribed(orderId)) hub.publish(orderId, event, snapshot(orderId));
    }
}
