package com.tomato.live.auth;

import com.tomato.live.common.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Arrays;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

@Component
public class AuthInterceptor implements HandlerInterceptor {
    private final JwtService jwt;

    public AuthInterceptor(JwtService jwt) {
        this.jwt = jwt;
    }

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) {
        if (!(handler instanceof HandlerMethod hm)) return true;
        RequireRole rule = hm.getMethodAnnotation(RequireRole.class);
        if (rule == null) rule = hm.getBeanType().getAnnotation(RequireRole.class);
        if (rule == null) return true;

        String token = null;
        String header = req.getHeader("Authorization");
        if (header != null && header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            token = header.substring(7).trim();
        } else if (rule.queryToken()) {
            token = req.getParameter("token");
        }
        if (token == null || token.isEmpty()) throw ApiException.unauthorized("Missing bearer token");

        Actor actor = jwt.verify(token);
        if (!actor.isAdmin() && !Arrays.asList(rule.value()).contains(actor.role())) {
            throw ApiException.forbidden("Role '" + actor.role() + "' may not call this endpoint");
        }
        req.setAttribute("actor", actor);
        return true;
    }
}
