package com.tomato.live;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tomato.live.orders.OrderStateMachine;
import org.junit.jupiter.api.Test;

class OrderStateMachineTest {
    @Test
    void happyPathIsLegal() {
        assertTrue(OrderStateMachine.canTransition("PLACED", "ACCEPTED"));
        assertTrue(OrderStateMachine.canTransition("ACCEPTED", "READY"));
        assertTrue(OrderStateMachine.canTransition("READY", "PICKED_UP"));
        assertTrue(OrderStateMachine.canTransition("PICKED_UP", "DELIVERED"));
    }

    @Test
    void skippingOrGoingBackwardsIsIllegal() {
        assertFalse(OrderStateMachine.canTransition("PLACED", "READY"));
        assertFalse(OrderStateMachine.canTransition("PLACED", "DELIVERED"));
        assertFalse(OrderStateMachine.canTransition("READY", "ACCEPTED"));
        assertFalse(OrderStateMachine.canTransition("DELIVERED", "PLACED"));
    }

    @Test
    void cancellationRules() {
        assertTrue(OrderStateMachine.canTransition("PLACED", "CANCELLED"));
        assertTrue(OrderStateMachine.canTransition("ACCEPTED", "CANCELLED"));
        assertTrue(OrderStateMachine.canTransition("READY", "CANCELLED"));
        assertFalse(OrderStateMachine.canTransition("PICKED_UP", "CANCELLED"));
        assertFalse(OrderStateMachine.canTransition("DELIVERED", "CANCELLED"));
        assertFalse(OrderStateMachine.canTransition("CANCELLED", "PLACED"));
    }
}
