package com.tomato.live;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tomato.live.common.Point;
import com.tomato.live.config.AppProps;
import com.tomato.live.tracking.EtaCalculator;
import org.junit.jupiter.api.Test;

class EtaCalculatorTest {
    private final EtaCalculator eta = new EtaCalculator(new AppProps("s", "", false, false, "w", 300, 60, 100,
            new AppProps.Dispatch(8, 30, 4, 3, 30), new AppProps.Eta(22, 1.3), new AppProps.Support("", "m")));
    private final Point restaurant = new Point(12.9716, 77.5946);
    private final Point customer = new Point(12.9916, 77.6146);

    @Test
    void noRiderMeansNoEta() {
        assertNull(eta.seconds("READY", null, restaurant, customer));
    }

    @Test
    void finishedOrdersHaveNoEta() {
        assertNull(eta.seconds("DELIVERED", restaurant, restaurant, customer));
    }

    @Test
    void etaShrinksAsRiderApproachesCustomer() {
        Point far = new Point(12.9716, 77.5946);
        Point near = new Point(12.9900, 77.6130);
        Long farEta = eta.seconds("PICKED_UP", far, restaurant, customer);
        Long nearEta = eta.seconds("PICKED_UP", near, restaurant, customer);
        assertNotNull(farEta);
        assertNotNull(nearEta);
        assertTrue(nearEta < farEta);
    }

    @Test
    void etaHasAOneMinuteFloorAndIsSensible() {
        assertEquals(60L, eta.seconds("PICKED_UP", customer, restaurant, customer));
        Long e = eta.seconds("PICKED_UP", restaurant, restaurant, customer); // about 3 km straight line
        assertTrue(e > 300 && e < 1200, "got " + e);
    }
}
