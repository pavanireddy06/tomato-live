package com.tomato.live.payments;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.auth.Actor;
import com.tomato.live.common.ApiException;
import com.tomato.live.common.OrderEvents;
import com.tomato.live.common.Tx;
import com.tomato.live.config.AppProps;
import com.tomato.live.tracking.TrackingHub;
import com.tomato.live.tracking.TrackingService;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PaymentService {
    private static final BigDecimal TOLERANCE = new BigDecimal("0.01");

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final AppProps props;
    private final OrderEvents events;
    private final TrackingService tracking;
    private final TrackingHub hub;

    public PaymentService(JdbcTemplate jdbc, ObjectMapper mapper, AppProps props, OrderEvents events,
                          TrackingService tracking, TrackingHub hub) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.props = props;
        this.events = events;
        this.tracking = tracking;
        this.hub = hub;
    }

    /** Entry point for the webhook: verify the signature over the raw bytes, then process once. */
    public Map<String, Object> processSigned(String signatureHeader, byte[] raw) {
        SignatureVerifier.Result r = SignatureVerifier.verify(props.webhookSecret(), signatureHeader, raw,
                props.webhookToleranceSeconds(), Instant.now().getEpochSecond());
        if (r == SignatureVerifier.Result.STALE) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "STALE_TIMESTAMP", "Webhook timestamp is outside the allowed window");
        }
        if (r != SignatureVerifier.Result.OK) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", "Webhook signature is missing or invalid");
        }
        JsonNode evt;
        try {
            evt = mapper.readTree(raw);
        } catch (IOException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_JSON", "Webhook body is not valid JSON");
        }
        return handle(evt);
    }

    @Transactional
    public Map<String, Object> handle(JsonNode evt) {
        String eventId = evt.path("id").asText("");
        String type = evt.path("type").asText("");
        if (eventId.isBlank() || type.isBlank()) throw ApiException.badRequest("Event needs id and type");
        if (!"payment.succeeded".equals(type)) return Map.of("status", "ignored", "type", type);

        JsonNode data = evt.path("data");
        UUID orderId;
        try {
            orderId = UUID.fromString(data.path("order_id").asText(""));
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("data.order_id must be a UUID");
        }
        if (!data.path("amount").isNumber()) throw ApiException.badRequest("data.amount must be a number");
        BigDecimal amount = data.path("amount").decimalValue();

        // Lock the order first: concurrent deliveries of the same event serialise here.
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select status, payment_status, total from orders where id = ? for update", orderId);
        if (rows.isEmpty()) throw ApiException.notFound("Order not found");
        Map<String, Object> o = rows.get(0);
        BigDecimal total = (BigDecimal) o.get("total");
        if (!amountMatches(amount, total)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "AMOUNT_MISMATCH",
                    "Paid amount " + amount + " does not match order total " + total);
        }

        int fresh = jdbc.update("insert into payment_events(id, order_id, amount) values (?, ?, ?) on conflict (id) do nothing",
                eventId, orderId, amount);
        if (fresh == 0) {
            return Map.of("status", "duplicate", "order_id", orderId); // replay: acknowledged, nothing re-applied
        }

        String status = (String) o.get("status");
        String paymentStatus = (String) o.get("payment_status");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("order_id", orderId);
        if ("PAID".equals(paymentStatus) || "REFUND_PENDING".equals(paymentStatus)) {
            out.put("status", "already_paid");
        } else if ("PLACED".equals(status)) {
            jdbc.update("update orders set status = 'ACCEPTED', payment_status = 'PAID', accepted_at = now(), updated_at = now() where id = ?", orderId);
            events.record(orderId, "PAYMENT_SUCCEEDED", Map.of("event_id", eventId, "amount", amount));
            events.record(orderId, "STATUS_ACCEPTED", Map.of("from", "PLACED", "by", "payment"));
            out.put("status", "processed");
            Tx.afterCommit(() -> hub.publish(orderId, "payment", tracking.snapshot(orderId)));
        } else if ("CANCELLED".equals(status)) {
            jdbc.update("update orders set payment_status = 'REFUND_PENDING', updated_at = now() where id = ?", orderId);
            events.record(orderId, "PAYMENT_AFTER_CANCEL", Map.of("event_id", eventId));
            out.put("status", "refund_pending");
        } else {
            jdbc.update("update orders set payment_status = 'PAID', updated_at = now() where id = ?", orderId);
            events.record(orderId, "PAYMENT_SUCCEEDED", Map.of("event_id", eventId, "amount", amount));
            out.put("status", "processed");
        }
        out.put("order_status", jdbc.queryForObject("select status from orders where id = ?", String.class, orderId));
        return out;
    }

    /** Mock payment provider: builds a signed payment.succeeded event and delivers it through the real webhook path. */
    public Map<String, Object> mockPay(Actor actor, UUID orderId) {
        if (!props.mockPaymentsEnabled()) throw ApiException.notFound("Mock payments are disabled");
        List<Map<String, Object>> rows = jdbc.queryForList("select customer_id, total from orders where id = ?", orderId);
        if (rows.isEmpty()) throw ApiException.notFound("Order not found");
        if (!actor.isAdmin() && !actor.id().equals(rows.get(0).get("customer_id"))) {
            throw ApiException.forbidden("Not your order");
        }
        try {
            Map<String, Object> event = Map.of(
                    "id", "evt_mock_" + UUID.randomUUID(),
                    "type", "payment.succeeded",
                    "data", Map.of("order_id", orderId.toString(), "amount", rows.get(0).get("total")));
            byte[] raw = mapper.writeValueAsString(event).getBytes(StandardCharsets.UTF_8);
            long t = Instant.now().getEpochSecond();
            String header = "t=" + t + ",v1=" + SignatureVerifier.sign(props.webhookSecret(), t, raw);
            return processSigned(header, raw);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Accepts the exact total, or the total in minor units (for providers that send paise/cents). */
    private static boolean amountMatches(BigDecimal amount, BigDecimal total) {
        return amount.subtract(total).abs().compareTo(TOLERANCE) <= 0
                || amount.subtract(total.multiply(BigDecimal.valueOf(100))).abs().compareTo(TOLERANCE) <= 0;
    }
}
