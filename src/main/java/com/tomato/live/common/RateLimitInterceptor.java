package com.tomato.live.common;

import com.tomato.live.config.AppProps;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/** Per-caller token bucket (bonus: rate limiting). Webhook and eval hooks are exempt. */
@Component
public class RateLimitInterceptor implements HandlerInterceptor {
    private final ConcurrentHashMap<String, double[]> buckets = new ConcurrentHashMap<>(); // [tokens, lastNanos]
    private final double rps;
    private final double burst;

    public RateLimitInterceptor(AppProps props) {
        this.rps = props.rateLimitRps();
        this.burst = Math.max(1, props.rateLimitRps() * 2.0);
    }

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) {
        if (rps <= 0 || req.getDispatcherType() != DispatcherType.REQUEST) return true;
        String path = req.getRequestURI();
        if (path.startsWith("/api/payments/webhook") || path.startsWith("/api/eval")) return true;

        String key = req.getHeader("Authorization");
        if (key == null) {
            String fwd = req.getHeader("X-Forwarded-For");
            key = fwd != null ? fwd.split(",")[0].trim() : req.getRemoteAddr();
        }
        double[] b = buckets.computeIfAbsent(key, k -> new double[] {burst, System.nanoTime()});
        boolean allowed;
        synchronized (b) {
            long now = System.nanoTime();
            b[0] = Math.min(burst, b[0] + (now - b[1]) / 1e9 * rps);
            b[1] = now;
            allowed = b[0] >= 1;
            if (allowed) b[0] -= 1;
        }
        if (!allowed) {
            res.setHeader("Retry-After", "1");
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", "Too many requests, slow down");
        }
        return true;
    }

    @Scheduled(fixedDelay = 60_000)
    void evictIdle() {
        long cutoff = System.nanoTime() - 120_000_000_000L;
        buckets.entrySet().removeIf(e -> e.getValue()[1] < cutoff);
    }
}
