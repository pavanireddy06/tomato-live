package com.tomato.live.auth;

import com.tomato.live.common.ApiException;
import com.tomato.live.config.AppProps;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Test hook used by the automated evaluation. Only exists when EVAL_ENABLED=true. */
@RestController
@RequestMapping("/api/eval")
@Tag(name = "Eval hooks")
public class EvalController {
    private static final int MAX_PER_ROLE = 2000;
    private static final double DEFAULT_LAT = 12.9716;
    private static final double DEFAULT_LNG = 77.5946;

    public record Near(Double lat, Double lng) {}

    public record EvalRequest(Integer riders, Integer restaurants, Integer customers, Near near, Integer riderCapacity) {}

    private final JdbcTemplate jdbc;
    private final JwtService jwt;
    private final AppProps props;

    public EvalController(JdbcTemplate jdbc, JwtService jwt, AppProps props) {
        this.jdbc = jdbc;
        this.jwt = jwt;
        this.props = props;
    }

    @PostMapping("/actors")
    @Transactional
    @Operation(summary = "Create riders, restaurants and customers near a point and return their tokens",
            description = "Request: {riders, restaurants, customers, near:{lat,lng}, rider_capacity}. Riders start online at a location near `near`.")
    public Map<String, Object> actors(@RequestBody(required = false) EvalRequest req) {
        if (!props.evalEnabled()) throw ApiException.notFound("Eval hooks are disabled");
        EvalRequest r = req == null ? new EvalRequest(0, 0, 0, null, null) : req;
        int nRiders = clamp(r.riders());
        int nRestaurants = clamp(r.restaurants());
        int nCustomers = clamp(r.customers());
        int capacity = r.riderCapacity() == null || r.riderCapacity() < 1 ? 2 : Math.min(r.riderCapacity(), 10);
        double lat = r.near() != null && r.near().lat() != null ? r.near().lat() : DEFAULT_LAT;
        double lng = r.near() != null && r.near().lng() != null ? r.near().lng() : DEFAULT_LNG;

        List<Object[]> actorRows = new ArrayList<>();
        List<Object[]> riderRows = new ArrayList<>();
        List<Object[]> locationRows = new ArrayList<>();
        List<Map<String, Object>> riders = new ArrayList<>();
        List<Map<String, Object>> restaurants = new ArrayList<>();
        List<Map<String, Object>> customers = new ArrayList<>();

        for (int i = 0; i < nRiders; i++) {
            UUID id = UUID.randomUUID();
            double la = jitter(lat), ln = jitter(lng);
            actorRows.add(new Object[] {id, "rider", "rider-" + (i + 1), la, ln});
            riderRows.add(new Object[] {id, capacity});
            locationRows.add(new Object[] {id, la, ln});
            riders.add(entry(id, "rider", capacity));
        }
        for (int i = 0; i < nRestaurants; i++) {
            UUID id = UUID.randomUUID();
            actorRows.add(new Object[] {id, "restaurant", "restaurant-" + (i + 1), jitter(lat), jitter(lng)});
            restaurants.add(entry(id, "restaurant", null));
        }
        for (int i = 0; i < nCustomers; i++) {
            UUID id = UUID.randomUUID();
            actorRows.add(new Object[] {id, "customer", "customer-" + (i + 1), jitter(lat), jitter(lng)});
            customers.add(entry(id, "customer", null));
        }

        if (!actorRows.isEmpty()) {
            jdbc.batchUpdate("insert into actors(id, role, name, lat, lng) values (?,?,?,?,?)", actorRows);
        }
        if (!riderRows.isEmpty()) {
            jdbc.batchUpdate("insert into riders(id, capacity) values (?,?)", riderRows);
            jdbc.batchUpdate("insert into rider_locations(rider_id, lat, lng) values (?,?,?)", locationRows);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("riders", riders);
        out.put("restaurants", restaurants);
        out.put("customers", customers);
        return out;
    }

    private Map<String, Object> entry(UUID id, String role, Integer capacity) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("token", jwt.issue(id, role, AuthController.TOKEN_TTL_SECONDS));
        if (capacity != null) m.put("capacity", capacity);
        return m;
    }

    private static int clamp(Integer n) {
        return n == null ? 0 : Math.max(0, Math.min(n, MAX_PER_ROLE));
    }

    private static double jitter(double center) {
        return center + ThreadLocalRandom.current().nextDouble(-0.01, 0.01);
    }
}
