package com.tomato.live.auth;

import java.util.UUID;

/** The authenticated caller, resolved from the JWT. */
public record Actor(UUID id, String role) {
    public boolean isAdmin() { return "admin".equals(role); }
    public boolean is(String r) { return r.equals(role); }
}
