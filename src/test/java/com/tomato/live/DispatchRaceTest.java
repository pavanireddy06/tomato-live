package com.tomato.live;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.tomato.live.auth.Actor;
import com.tomato.live.common.ApiException;
import com.tomato.live.dispatch.JobQueue;
import com.tomato.live.dispatch.OfferService;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Runs the real dispatch workers against a real Postgres and hammers accept from many threads at once.
 * Skipped automatically when Docker is not available.
 */
@SpringBootTest(properties = {"tomato.dispatch.offer-ttl-seconds=3", "tomato.rate-limit-rps=0"})
@Testcontainers(disabledWithoutDocker = true)
class DispatchRaceTest {
    @Container
    static PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", pg::getJdbcUrl);
        r.add("spring.datasource.username", pg::getUsername);
        r.add("spring.datasource.password", pg::getPassword);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired OfferService offerService;
    @Autowired JobQueue queue;

    @BeforeEach
    void clean() {
        jdbc.execute("truncate jobs, order_events, offers, orders, rider_locations, riders, actors, payment_events cascade");
    }

    @Test
    void parallelAcceptsNeverDoubleAssignOrExceedCapacity() throws Exception {
        int riders = 10, capacity = 2, orders = 30;
        UUID restaurant = actor("restaurant");
        UUID customer = actor("customer");
        List<UUID> riderIds = IntStream.range(0, riders).mapToObj(i -> rider(capacity, 12.97 + i * 0.001)).toList();
        IntStream.range(0, orders).forEach(i -> readyOrder(customer, restaurant));

        ExecutorService pool = Executors.newFixedThreadPool(riders * 2);
        AtomicBoolean stop = new AtomicBoolean(false);
        for (UUID rid : riderIds) {
            for (int copy = 0; copy < 2; copy++) { // two competing "devices" per rider
                pool.submit(() -> {
                    while (!stop.get()) {
                        try {
                            jdbc.update("update rider_locations set updated_at = now() where rider_id = ?", rid);
                            for (UUID offerId : jdbc.queryForList(
                                    "select id from offers where rider_id = ? and status = 'PENDING'", UUID.class, rid)) {
                                try {
                                    offerService.accept(new Actor(rid, "rider"), rid, offerId);
                                } catch (ApiException expected) {
                                    // lost the race, expired or at capacity: all fine
                                }
                            }
                            Thread.sleep(15);
                        } catch (InterruptedException ie) {
                            return;
                        }
                    }
                });
            }
        }

        Awaitility.await().atMost(Duration.ofSeconds(45)).pollInterval(Duration.ofMillis(250)).until(
                () -> jdbc.queryForObject("select count(*) from orders where rider_id is not null", Integer.class) == riders * capacity);
        Thread.sleep(1500); // keep racing a little longer: nothing more may be assigned
        stop.set(true);
        pool.shutdown();
        pool.awaitTermination(10, TimeUnit.SECONDS);

        assertEquals(0, count("select count(*) from (select order_id from offers where status = 'ACCEPTED' group by order_id having count(*) > 1) x"));
        assertEquals(0, count("select count(*) from riders where active_load > capacity"));
        assertEquals(riders * capacity, count("select count(*) from orders where rider_id is not null"));
        assertEquals(0, count("select count(*) from riders r where r.active_load <> (select count(*) from orders o where o.rider_id = r.id)"));
    }

    @Test
    void acceptAfterTimeoutIsRejectedAndOrderStaysUnassigned() throws Exception {
        UUID restaurant = actor("restaurant");
        UUID customer = actor("customer");
        UUID rid = rider(2, 12.97);
        UUID orderId = readyOrder(customer, restaurant);

        Awaitility.await().atMost(Duration.ofSeconds(10)).until(
                () -> count("select count(*) from offers where status = 'PENDING'") == 1);
        UUID offerId = jdbc.queryForObject("select id from offers where order_id = ?", UUID.class, orderId);

        Thread.sleep(3500); // offer-ttl-seconds=3
        ApiException e = assertThrows(ApiException.class, () -> offerService.accept(new Actor(rid, "rider"), rid, offerId));
        assertEquals(409, e.status().value());
        assertNull(jdbc.queryForObject("select rider_id from orders where id = ?", UUID.class, orderId));
        assertEquals(0, count("select active_load from riders where id = '" + rid + "'"));
    }

    private int count(String sql) {
        return jdbc.queryForObject(sql, Integer.class);
    }

    private UUID actor(String role) {
        UUID id = UUID.randomUUID();
        jdbc.update("insert into actors(id, role, name, lat, lng) values (?,?,?,?,?)", id, role, role, 12.97, 77.59);
        return id;
    }

    private UUID rider(int capacity, double lat) {
        UUID id = UUID.randomUUID();
        jdbc.update("insert into actors(id, role, name, lat, lng) values (?,?,?,?,?)", id, "rider", "rider", lat, 77.59);
        jdbc.update("insert into riders(id, capacity) values (?,?)", id, capacity);
        jdbc.update("insert into rider_locations(rider_id, lat, lng) values (?,?,?)", id, lat, 77.59);
        return id;
    }

    private UUID readyOrder(UUID customer, UUID restaurant) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                insert into orders(id, customer_id, restaurant_id, status, payment_status, total,
                                   pickup_lat, pickup_lng, dropoff_lat, dropoff_lng, ready_at)
                values (?, ?, ?, 'READY', 'PAID', 100, 12.97, 77.59, 12.98, 77.60, now())
                """, id, customer, restaurant);
        queue.dispatch(id);
        return id;
    }
}
