package com.tomato.live.riders;

import com.tomato.live.common.OrderEvents;
import com.tomato.live.config.AppProps;
import com.tomato.live.dispatch.JobQueue;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * A rider is online while their last ping is younger than 60 s (derived from rider_locations.updated_at, so there is
 * no flag that can drift). This sweeper reacts to riders going silent and heals lost dispatch work.
 */
@Component
public class OfflineSweeper {
    private final JdbcTemplate jdbc;
    private final JobQueue queue;
    private final OrderEvents events;
    private final double offlineSeconds;

    public OfflineSweeper(JdbcTemplate jdbc, JobQueue queue, OrderEvents events, AppProps props) {
        this.jdbc = jdbc;
        this.queue = queue;
        this.events = events;
        this.offlineSeconds = props.riderOfflineSeconds();
    }

    /** Pending offers held by silent riders are released immediately instead of waiting for the 30 s timer. */
    @Scheduled(fixedDelay = 5_000, initialDelay = 5_000)
    @Transactional
    public void releaseOffersOfOfflineRiders() {
        List<Map<String, Object>> released = jdbc.queryForList("""
                update offers o set status = 'EXPIRED', responded_at = now()
                from rider_locations l
                where o.status = 'PENDING' and l.rider_id = o.rider_id
                  and l.updated_at < now() - make_interval(secs => ?)
                returning o.id as offer_id, o.order_id
                """, offlineSeconds);
        for (Map<String, Object> r : released) {
            UUID orderId = (UUID) r.get("order_id");
            events.record(orderId, "OFFER_RELEASED_RIDER_OFFLINE", Map.of("offer_id", r.get("offer_id").toString()));
            queue.dispatch(orderId);
        }
    }

    /** Safety net: a READY, unassigned order with no live offer and no queued job (crash, lost job) is re-queued. */
    @Scheduled(fixedDelay = 15_000, initialDelay = 15_000)
    public void requeueStuckOrders() {
        jdbc.update("""
                insert into jobs(type, payload)
                select 'DISPATCH', jsonb_build_object('order_id', o.id::text)
                from orders o
                where o.status = 'READY' and o.rider_id is null
                  and coalesce(o.ready_at, o.created_at) < now() - interval '20 seconds'
                  and not exists (select 1 from offers x where x.order_id = o.id and x.status = 'PENDING' and x.expires_at > now())
                  and not exists (select 1 from jobs j where j.type = 'DISPATCH' and j.payload->>'order_id' = o.id::text)
                """);
    }
}
