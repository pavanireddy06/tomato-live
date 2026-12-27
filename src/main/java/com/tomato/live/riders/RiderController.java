package com.tomato.live.riders;

import com.tomato.live.auth.Actor;
import com.tomato.live.auth.RequireRole;
import com.tomato.live.common.ApiException;
import com.tomato.live.config.AppProps;
import com.tomato.live.dispatch.OfferService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import com.fasterxml.jackson.annotation.JsonAlias;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = "Riders")
@RequireRole("rider")
public class RiderController {
    public record LocationRequest(
            @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") @JsonAlias("latitude") Double lat,
            @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") @JsonAlias({"lon", "longitude"}) Double lng) {}

    private final LocationService locations;
    private final OfferService offers;
    private final JdbcTemplate jdbc;
    private final long offlineSeconds;

    public RiderController(LocationService locations, OfferService offers, JdbcTemplate jdbc, AppProps props) {
        this.locations = locations;
        this.offers = offers;
        this.jdbc = jdbc;
        this.offlineSeconds = props.riderOfflineSeconds();
    }

    @PostMapping("/api/riders/{id}/location")
    @Operation(summary = "Rider location ping (send every ~5 s)",
            description = "Body {lat, lng}. Riders silent for 60 s are treated as offline and receive no offers.")
    public Map<String, Object> location(@RequestAttribute("actor") Actor actor, @PathVariable UUID id,
                                        @Valid @RequestBody LocationRequest req) {
        if (!actor.isAdmin() && !actor.id().equals(id)) throw ApiException.forbidden("You can only report your own location");
        locations.ping(id, req.lat(), req.lng());
        return Map.of("status", "ok", "recorded_at", Instant.now());
    }

    @GetMapping("/api/riders/{id}/offers")
    @Operation(summary = "Pending offers for this rider")
    public OfferService.OffersResponse offers(@RequestAttribute("actor") Actor actor, @PathVariable UUID id) {
        return offers.list(actor, id);
    }

    @PostMapping("/api/riders/{id}/offers/{offerId}/accept")
    @Operation(summary = "Accept an offer",
            description = "Succeeds only if the offer is still PENDING and inside its 30 s window and the rider has spare capacity. "
                    + "Late or contested accepts return 409 (OFFER_EXPIRED, OFFER_NOT_PENDING, RIDER_AT_CAPACITY, ORDER_UNAVAILABLE). "
                    + "Retrying a successful accept is safe.")
    public OfferService.AcceptView accept(@RequestAttribute("actor") Actor actor, @PathVariable UUID id, @PathVariable UUID offerId) {
        return offers.accept(actor, id, offerId);
    }

    @PostMapping("/api/riders/{id}/offers/{offerId}/reject")
    @Operation(summary = "Decline an offer so the order moves to the next rider immediately")
    public Map<String, Object> reject(@RequestAttribute("actor") Actor actor, @PathVariable UUID id, @PathVariable UUID offerId) {
        return offers.reject(actor, id, offerId);
    }

    @GetMapping("/api/riders/{id}")
    @Operation(summary = "Rider status: online flag, load and last known position")
    public Map<String, Object> status(@RequestAttribute("actor") Actor actor, @PathVariable UUID id) {
        if (!actor.isAdmin() && !actor.id().equals(id)) throw ApiException.forbidden("You can only view yourself");
        List<Map<String, Object>> rows = jdbc.queryForList("""
                select r.capacity, r.active_load, l.lat, l.lng, l.updated_at
                from riders r left join rider_locations l on l.rider_id = r.id where r.id = ?
                """, id);
        if (rows.isEmpty()) throw ApiException.notFound("Rider not found");
        Map<String, Object> r = rows.get(0);
        Timestamp seen = (Timestamp) r.get("updated_at");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("capacity", r.get("capacity"));
        out.put("active_load", r.get("active_load"));
        out.put("online", seen != null && seen.toInstant().isAfter(Instant.now().minusSeconds(offlineSeconds)));
        out.put("last_seen", seen == null ? null : seen.toInstant());
        out.put("lat", r.get("lat"));
        out.put("lng", r.get("lng"));
        return out;
    }
}
