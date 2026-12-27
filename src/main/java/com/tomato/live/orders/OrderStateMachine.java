package com.tomato.live.orders;

import java.util.Map;
import java.util.Set;

/** The only legal order transitions. Everything else is rejected with 409 ILLEGAL_TRANSITION. */
public final class OrderStateMachine {
    private static final Map<String, Set<String>> NEXT = Map.of(
            "PLACED", Set.of("ACCEPTED", "CANCELLED"),
            "ACCEPTED", Set.of("READY", "CANCELLED"),
            "READY", Set.of("PICKED_UP", "CANCELLED"),
            "PICKED_UP", Set.of("DELIVERED"),
            "DELIVERED", Set.of(),
            "CANCELLED", Set.of());

    private OrderStateMachine() {}

    public static boolean canTransition(String from, String to) {
        return NEXT.getOrDefault(from, Set.of()).contains(to);
    }

    public static Set<String> allowedFrom(String from) {
        return NEXT.getOrDefault(from, Set.of());
    }

    public static boolean isTerminal(String status) {
        return "DELIVERED".equals(status) || "CANCELLED".equals(status);
    }
}
