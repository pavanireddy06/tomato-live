package com.tomato.live.orders;

import com.tomato.live.common.Point;
import com.tomato.live.tracking.Snapshot;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public record OrderView(
        UUID id,
        String status,
        BigDecimal total,
        String paymentStatus,
        UUID customerId,
        UUID restaurantId,
        UUID riderId,
        List<Map<String, Object>> items,
        Point pickup,
        Point dropoff,
        Instant createdAt,
        Instant updatedAt,
        Instant readyAt,
        Instant assignedAt,
        Snapshot tracking) {

    public OrderView withTracking(Snapshot snapshot) {
        return new OrderView(id, status, total, paymentStatus, customerId, restaurantId, riderId, items, pickup,
                dropoff, createdAt, updatedAt, readyAt, assignedAt, snapshot);
    }
}
