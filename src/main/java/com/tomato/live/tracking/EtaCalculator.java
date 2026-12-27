package com.tomato.live.tracking;

import com.tomato.live.common.Geo;
import com.tomato.live.common.Point;
import com.tomato.live.config.AppProps;
import org.springframework.stereotype.Component;

/**
 * ETA = remaining road distance / average speed. Road distance is straight-line distance times a detour factor.
 * READY with a rider assigned: rider -> restaurant -> customer. PICKED_UP: rider -> customer.
 */
@Component
public class EtaCalculator {
    private static final long MIN_SECONDS = 60;

    private final double speedKmh;
    private final double roadFactor;

    public EtaCalculator(AppProps props) {
        this.speedKmh = props.eta().speedKmh();
        this.roadFactor = props.eta().roadFactor();
    }

    /** Returns null when no meaningful ETA exists (no rider yet, or the order is finished). */
    public Long seconds(String status, Point rider, Point pickup, Point dropoff) {
        if (rider == null) return null;
        double km;
        if ("READY".equals(status)) {
            km = Geo.km(rider, pickup) + Geo.km(pickup, dropoff);
        } else if ("PICKED_UP".equals(status)) {
            km = Geo.km(rider, dropoff);
        } else {
            return null;
        }
        long seconds = Math.round(km * roadFactor / speedKmh * 3600.0);
        return Math.max(MIN_SECONDS, seconds);
    }
}
