package com.tomato.live.payments;

import com.tomato.live.auth.Actor;
import com.tomato.live.auth.RequireRole;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = "Payments")
public class PaymentController {
    public record MockPayRequest(UUID orderId) {}

    private final PaymentService payments;

    public PaymentController(PaymentService payments) {
        this.payments = payments;
    }

    @PostMapping("/api/payments/webhook")
    @Operation(summary = "Payment provider webhook (signed)",
            description = "Header X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, \"<t>.<raw body>\")>. "
                    + "Forged signatures and timestamps outside a 5 minute window get 401. A repeated event id is "
                    + "acknowledged with status=duplicate and has no further effect. payment.succeeded moves PLACED to ACCEPTED.")
    public Map<String, Object> webhook(@RequestHeader(value = "X-Signature", required = false) String signature,
                                       @RequestBody(required = false) byte[] raw) {
        return payments.processSigned(signature, raw == null ? new byte[0] : raw);
    }

    @PostMapping("/api/payments/mock/pay")
    @RequireRole("customer")
    @Operation(summary = "Mock provider: pay an order (demo only, needs MOCK_PAYMENTS_ENABLED=true)",
            description = "Builds a signed payment.succeeded event for the order and delivers it through the real webhook code path.")
    public Map<String, Object> mockPay(@RequestAttribute("actor") Actor actor, @RequestBody MockPayRequest req) {
        if (req == null || req.orderId() == null) {
            throw com.tomato.live.common.ApiException.badRequest("order_id is required");
        }
        return payments.mockPay(actor, req.orderId());
    }
}
