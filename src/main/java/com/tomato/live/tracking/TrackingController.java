package com.tomato.live.tracking;

import com.tomato.live.auth.Actor;
import com.tomato.live.auth.RequireRole;
import com.tomato.live.orders.OrderService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@Tag(name = "Tracking")
public class TrackingController {
    private final OrderService orders;
    private final TrackingService tracking;
    private final TrackingHub hub;

    public TrackingController(OrderService orders, TrackingService tracking, TrackingHub hub) {
        this.orders = orders;
        this.tracking = tracking;
        this.hub = hub;
    }

    @GetMapping("/api/orders/{id}/track")
    @RequireRole(value = {"customer", "restaurant", "rider"}, queryToken = true)
    @Operation(summary = "Live order tracking (Server-Sent Events)",
            description = "Send Authorization: Bearer <token>, or ?token=<jwt> for browser EventSource. "
                    + "Events: snapshot (sent on connect), status (order status changed), rider_assigned, "
                    + "location (rider moved; includes recomputed eta_seconds and eta_at), payment. "
                    + "Every event carries {order_id, status, rider_id, rider_location, rider_online, eta_seconds, eta_at}. "
                    + "The stream ends after DELIVERED or CANCELLED.")
    public ResponseEntity<SseEmitter> track(@RequestAttribute("actor") Actor actor, @PathVariable UUID id) {
        orders.assertCanView(actor, id);
        SseEmitter emitter = hub.subscribe(id, tracking.snapshot(id));
        return ResponseEntity.ok()
                .header("Cache-Control", "no-cache")
                .header("X-Accel-Buffering", "no")
                .body(emitter);
    }
}
