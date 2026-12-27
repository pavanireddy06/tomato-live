package com.tomato.live.orders;

import com.fasterxml.jackson.databind.JsonNode;
import com.tomato.live.auth.Actor;
import com.tomato.live.auth.RequireRole;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = "Orders")
public class OrderController {
    public record StatusRequest(@NotBlank String status, String reason) {}

    private final OrderService orders;

    public OrderController(OrderService orders) {
        this.orders = orders;
    }

    @PostMapping("/api/orders")
    @RequireRole("customer")
    @Operation(summary = "Place an order (idempotent)",
            description = "Body: {restaurant_id, items:[{name, quantity, price}], delivery_location:{lat,lng}} "
                    + "(or a plain `total`; delivery defaults to the customer's saved location). "
                    + "Repeating the same Idempotency-Key with the same body returns the original order (200) instead "
                    + "of creating a second; a different body under the same key is rejected with 422. "
                    + "The order starts PLACED and becomes ACCEPTED only after the payment webhook succeeds.")
    public ResponseEntity<OrderView> create(@RequestAttribute("actor") Actor actor,
                                            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
                                            @RequestBody JsonNode body) {
        OrderService.CreateResult r = orders.create(actor, body, idempotencyKey);
        return ResponseEntity.status(r.created() ? HttpStatus.CREATED : HttpStatus.OK).body(r.order());
    }

    @GetMapping("/api/orders")
    @RequireRole({"customer", "restaurant", "rider", "admin"})
    @Operation(summary = "List my orders (latest 100)")
    public List<OrderView> list(@RequestAttribute("actor") Actor actor) {
        return orders.list(actor);
    }

    @GetMapping("/api/orders/{id}")
    @RequireRole({"customer", "restaurant", "rider", "admin"})
    @Operation(summary = "Get an order with live tracking info (rider position, ETA)")
    public OrderView get(@RequestAttribute("actor") Actor actor, @PathVariable UUID id) {
        return orders.get(actor, id);
    }

    @PostMapping("/api/orders/{id}/status")
    @RequireRole({"customer", "restaurant", "rider", "admin"})
    @Operation(summary = "Move an order to a new status",
            description = "Legal flow: PLACED > ACCEPTED > READY > PICKED_UP > DELIVERED. Restaurants mark READY, "
                    + "the assigned rider marks PICKED_UP and DELIVERED. Customers may cancel until the food is READY, "
                    + "restaurants until pickup. Anything else is 409 ILLEGAL_TRANSITION. Re-posting the current status is a no-op.")
    public OrderView updateStatus(@RequestAttribute("actor") Actor actor, @PathVariable UUID id,
                                  @Valid @RequestBody StatusRequest req) {
        return orders.updateStatus(actor, id, req.status(), req.reason());
    }
}
