package com.tomato.live.auth;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.common.ApiException;
import com.tomato.live.config.AppProps;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Service;

/** Minimal HS256 JWT (standard format, no library needed). */
@Service
public class JwtService {
    private static final Base64.Encoder ENC = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DEC = Base64.getUrlDecoder();
    private static final Set<String> ROLES = Set.of("customer", "restaurant", "rider", "admin");

    private final byte[] key;
    private final ObjectMapper mapper;

    public JwtService(AppProps props, ObjectMapper mapper) {
        this.key = props.jwtSecret().getBytes(StandardCharsets.UTF_8);
        this.mapper = mapper;
    }

    public String issue(UUID id, String role, long ttlSeconds) {
        try {
            long now = Instant.now().getEpochSecond();
            Map<String, Object> claims = new LinkedHashMap<>();
            claims.put("sub", id.toString());
            claims.put("role", role);
            claims.put("iat", now);
            claims.put("exp", now + ttlSeconds);
            String header = ENC.encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
            String payload = ENC.encodeToString(mapper.writeValueAsBytes(claims));
            String unsigned = header + "." + payload;
            return unsigned + "." + ENC.encodeToString(hmac(unsigned));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    public Actor verify(String token) {
        String[] parts = token.split("\\.");
        if (parts.length != 3) throw ApiException.unauthorized("Malformed token");
        try {
            byte[] given = DEC.decode(parts[2]);
            if (!MessageDigest.isEqual(hmac(parts[0] + "." + parts[1]), given)) {
                throw ApiException.unauthorized("Invalid token signature");
            }
            JsonNode claims = mapper.readTree(DEC.decode(parts[1]));
            if (claims.path("exp").asLong(0) < Instant.now().getEpochSecond()) {
                throw ApiException.unauthorized("Token expired");
            }
            String role = claims.path("role").asText("");
            if (!ROLES.contains(role)) throw ApiException.unauthorized("Unknown role in token");
            return new Actor(UUID.fromString(claims.path("sub").asText("")), role);
        } catch (IllegalArgumentException | IOException e) {
            throw ApiException.unauthorized("Malformed token");
        }
    }

    private byte[] hmac(String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
