package com.tomato.live.auth;

import com.tomato.live.common.ApiException;
import com.tomato.live.config.AppProps;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/auth")
@Tag(name = "Auth")
public class AuthController {
    public static final long TOKEN_TTL_SECONDS = 30L * 24 * 3600;
    private static final Set<String> ROLES = Set.of("customer", "restaurant", "rider", "admin");

    public record RegisterRequest(
            @NotBlank @Size(max = 100) String name,
            @NotBlank String role,
            Double lat,
            Double lng,
            @Min(1) @Max(10) Integer capacity) {}

    private final JdbcTemplate jdbc;
    private final JwtService jwt;
    private final AppProps props;

    public AuthController(JdbcTemplate jdbc, JwtService jwt, AppProps props) {
        this.jdbc = jdbc;
        this.jwt = jwt;
        this.props = props;
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    @Operation(summary = "Create an actor and get a JWT",
            description = "role is customer, restaurant, rider or admin. Admin needs the X-Admin-Key header "
                    + "to match ADMIN_BOOTSTRAP_KEY. Restaurants need lat/lng; riders accept an optional capacity (default 2).")
    public Map<String, Object> register(@Valid @RequestBody RegisterRequest req,
                                        @RequestHeader(value = "X-Admin-Key", required = false) String adminKey) {
        String role = req.role().toLowerCase();
        if (!ROLES.contains(role)) throw ApiException.badRequest("role must be one of customer, restaurant, rider, admin");
        if ("admin".equals(role)) {
            String expected = props.adminBootstrapKey();
            if (expected == null || expected.isBlank() || adminKey == null
                    || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), adminKey.getBytes(StandardCharsets.UTF_8))) {
                throw ApiException.forbidden("Admin registration needs a valid X-Admin-Key");
            }
        }
        if ("restaurant".equals(role) && (req.lat() == null || req.lng() == null)) {
            throw ApiException.badRequest("restaurants must provide lat and lng");
        }
        if (req.lat() != null && (req.lat() < -90 || req.lat() > 90)) throw ApiException.badRequest("lat out of range");
        if (req.lng() != null && (req.lng() < -180 || req.lng() > 180)) throw ApiException.badRequest("lng out of range");

        UUID id = UUID.randomUUID();
        jdbc.update("insert into actors(id, role, name, lat, lng) values (?,?,?,?,?)", id, role, req.name(), req.lat(), req.lng());
        if ("rider".equals(role)) {
            jdbc.update("insert into riders(id, capacity) values (?,?)", id, req.capacity() == null ? 2 : req.capacity());
        }
        return Map.of("id", id, "role", role, "token", jwt.issue(id, role, TOKEN_TTL_SECONDS));
    }

    @GetMapping("/me")
    @RequireRole({"customer", "restaurant", "rider", "admin"})
    @Operation(summary = "Who am I (decoded from the token)")
    public Map<String, Object> me(@RequestAttribute("actor") Actor actor) {
        return Map.of("id", actor.id(), "role", actor.role());
    }
}
