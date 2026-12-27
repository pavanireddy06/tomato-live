package com.tomato.live.riders;

import com.tomato.live.common.ApiException;
import com.tomato.live.tracking.TrackingService;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class LocationService {
    // Latest position only: one in-place update per ping on an UNLOGGED table (no WAL, HOT-update friendly).
    private static final String UPSERT = """
            insert into rider_locations(rider_id, lat, lng, updated_at) values (?, ?, ?, now())
            on conflict (rider_id) do update set lat = excluded.lat, lng = excluded.lng, updated_at = excluded.updated_at
            """;

    private final JdbcTemplate jdbc;
    private final TrackingService tracking;

    public LocationService(JdbcTemplate jdbc, TrackingService tracking) {
        this.jdbc = jdbc;
        this.tracking = tracking;
    }

    public void ping(UUID riderId, double lat, double lng) {
        try {
            jdbc.update(UPSERT, riderId, lat, lng);
        } catch (DataIntegrityViolationException e) {
            throw ApiException.notFound("Rider not found");
        }
        tracking.onRiderPing(riderId, lat, lng);
    }
}
