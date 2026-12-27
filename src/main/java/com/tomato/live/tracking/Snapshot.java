package com.tomato.live.tracking;

import com.tomato.live.common.Point;
import java.time.Instant;
import java.util.UUID;

/** What a customer sees about delivery progress: status, rider position and a live ETA. */
public record Snapshot(
        UUID orderId,
        String status,
        UUID riderId,
        Point riderLocation,
        Instant riderLocationAt,
        boolean riderOnline,
        Long etaSeconds,
        Instant etaAt) {}
