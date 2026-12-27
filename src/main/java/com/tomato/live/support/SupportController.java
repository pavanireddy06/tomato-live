package com.tomato.live.support;

import com.tomato.live.auth.Actor;
import com.tomato.live.auth.RequireRole;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = "AI support")
public class SupportController {
    public record AskRequest(@NotBlank @Size(max = 500) String question, UUID orderId) {}

    private final SupportService support;

    public SupportController(SupportService support) {
        this.support = support;
    }

    @PostMapping("/api/support/ask")
    @RequireRole({"customer", "admin"})
    @Operation(summary = "Ask support about an order (\"where is my order?\", \"why is it late?\")",
            description = "Answers come from tool calls over real order data (status, rider tracking, delay analysis). "
                    + "With ANTHROPIC_API_KEY set, Claude phrases the answer from tool results only; otherwise a deterministic "
                    + "fallback uses the same tools. order_id is optional and defaults to the customer's latest order. "
                    + "The response lists tools_used and, for delay questions, the structured delay classification.")
    public SupportService.SupportAnswer ask(@RequestAttribute("actor") Actor actor, @Valid @RequestBody AskRequest req) {
        return support.ask(actor, req.question(), req.orderId());
    }

    @GetMapping("/api/support/delay-report")
    @RequireRole("admin")
    @Operation(summary = "Ops: classify the delay reason of every active order",
            description = "Reasons: payment_pending, restaurant_delay, no_rider_available, rider_delay, on_time.")
    public Map<String, Object> delayReport() {
        return support.delayReport();
    }
}
