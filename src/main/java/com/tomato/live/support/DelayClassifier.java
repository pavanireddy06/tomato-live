package com.tomato.live.support;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Deterministic, explainable delay classification from the order's own timestamps. The support assistant gets this
 * as tool output, so "why is it late?" is answered from data, never guessed.
 */
@Component
public class DelayClassifier {
    public static final String PAYMENT_PENDING = "payment_pending";
    public static final String RESTAURANT_DELAY = "restaurant_delay";
    public static final String NO_RIDER_AVAILABLE = "no_rider_available";
    public static final String RIDER_DELAY = "rider_delay";
    public static final String ON_TIME = "on_time";

    static final long PAYMENT_GRACE_MIN = 5;
    static final long PREP_SLA_MIN = 25;
    static final long RIDER_SEARCH_SLA_MIN = 2;
    static final long PICKUP_SLA_MIN = 10;
    static final long DELIVERY_SLA_MIN = 35;

    /** Row columns: status, created_at, accepted_at, ready_at, assigned_at, picked_up_at, offers_tried, rider_seen. */
    public DelayAnalysis analyze(Map<String, Object> o, Instant now, long offlineSeconds) {
        String status = (String) o.get("status");
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("status", status);

        if ("DELIVERED".equals(status) || "CANCELLED".equals(status)) {
            return new DelayAnalysis(ON_TIME, false, "The order is already " + status.toLowerCase() + ".", ev);
        }
        Instant seen = ts(o, "rider_seen");
        boolean riderOffline = o.get("rider_id") != null && seen != null
                && Duration.between(seen, now).getSeconds() > offlineSeconds;

        if ("PLACED".equals(status)) {
            long m = minutesSince(ts(o, "created_at"), now);
            ev.put("minutes_since_placed", m);
            if (m >= PAYMENT_GRACE_MIN) {
                return new DelayAnalysis(PAYMENT_PENDING, true,
                        "The order was placed " + m + " minutes ago but payment has not been confirmed yet.", ev);
            }
        } else if ("ACCEPTED".equals(status)) {
            long m = minutesSince(ts(o, "accepted_at"), now);
            ev.put("minutes_since_accepted", m);
            if (m >= PREP_SLA_MIN) {
                return new DelayAnalysis(RESTAURANT_DELAY, true,
                        "The restaurant accepted the order " + m + " minutes ago and has not marked it ready.", ev);
            }
        } else if ("READY".equals(status) && o.get("rider_id") == null) {
            long m = minutesSince(ts(o, "ready_at"), now);
            ev.put("minutes_since_ready", m);
            ev.put("riders_offered", o.get("offers_tried"));
            if (m >= RIDER_SEARCH_SLA_MIN) {
                return new DelayAnalysis(NO_RIDER_AVAILABLE, true,
                        "The food has been ready for " + m + " minutes and no rider has accepted it yet.", ev);
            }
        } else if ("READY".equals(status)) {
            long m = minutesSince(ts(o, "assigned_at"), now);
            ev.put("minutes_since_assigned", m);
            ev.put("rider_online", !riderOffline);
            if (riderOffline) {
                return new DelayAnalysis(RIDER_DELAY, true, "The assigned rider's app has stopped reporting its location.", ev);
            }
            if (m >= PICKUP_SLA_MIN) {
                return new DelayAnalysis(RIDER_DELAY, true,
                        "A rider was assigned " + m + " minutes ago and has not picked the order up yet.", ev);
            }
        } else if ("PICKED_UP".equals(status)) {
            long m = minutesSince(ts(o, "picked_up_at"), now);
            ev.put("minutes_since_pickup", m);
            ev.put("rider_online", !riderOffline);
            if (riderOffline) {
                return new DelayAnalysis(RIDER_DELAY, true, "The rider's app has stopped reporting its location.", ev);
            }
            if (m >= DELIVERY_SLA_MIN) {
                return new DelayAnalysis(RIDER_DELAY, true, "The order was picked up " + m + " minutes ago and is still on its way.", ev);
            }
        }
        return new DelayAnalysis(ON_TIME, false, "Nothing looks delayed right now.", ev);
    }

    private static long minutesSince(Instant from, Instant now) {
        return from == null ? 0 : Math.max(0, Duration.between(from, now).toMinutes());
    }

    private static Instant ts(Map<String, Object> o, String key) {
        return o.get(key) instanceof Timestamp t ? t.toInstant() : null;
    }
}
