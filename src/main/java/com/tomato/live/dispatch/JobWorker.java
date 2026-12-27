package com.tomato.live.dispatch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.config.AppProps;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Async worker pool. Each worker claims one due job with FOR UPDATE SKIP LOCKED, runs the handler and deletes the job
 * in ONE transaction, so a crash mid-job rolls everything back and the job is simply picked up again.
 */
@Component
public class JobWorker {
    private static final Logger log = LoggerFactory.getLogger(JobWorker.class);
    private static final int MAX_ATTEMPTS = 20;

    private record Job(long id, String type, JsonNode payload, int attempts) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper mapper;
    private final DispatchService dispatch;
    private final int workers;
    private volatile boolean running = true;
    private Thread[] threads;

    public JobWorker(JdbcTemplate jdbc, TransactionTemplate tx, ObjectMapper mapper, DispatchService dispatch, AppProps props) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.mapper = mapper;
        this.dispatch = dispatch;
        this.workers = Math.max(1, props.dispatch().workers());
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        threads = new Thread[workers];
        for (int i = 0; i < workers; i++) {
            threads[i] = new Thread(this::loop, "job-worker-" + i);
            threads[i].setDaemon(true);
            threads[i].start();
        }
        log.info("Started {} job workers", workers);
    }

    @PreDestroy
    public void stop() {
        running = false;
    }

    private void loop() {
        while (running) {
            boolean didWork = false;
            try {
                didWork = runOnce();
            } catch (Exception e) {
                log.error("Job worker error", e);
            }
            if (!didWork) {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    boolean runOnce() {
        AtomicLong failedId = new AtomicLong(-1);
        int[] failedAttempts = {0};
        Boolean did = tx.execute(status -> {
            List<Job> due = jdbc.query("""
                    select id, type, payload::text as payload, attempts from jobs
                    where run_at <= now() order by run_at, id limit 1 for update skip locked
                    """, (rs, n) -> {
                try {
                    return new Job(rs.getLong("id"), rs.getString("type"), mapper.readTree(rs.getString("payload")), rs.getInt("attempts"));
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            });
            if (due.isEmpty()) return false;
            Job job = due.get(0);
            try {
                Duration retryIn = handle(job);
                if (retryIn == null) {
                    jdbc.update("delete from jobs where id = ?", job.id());
                } else {
                    jdbc.update("update jobs set run_at = now() + make_interval(secs => ?), attempts = attempts + 1 where id = ?",
                            (double) retryIn.toSeconds(), job.id());
                }
            } catch (Exception e) {
                log.warn("Job {} ({}) failed, will retry: {}", job.id(), job.type(), e.toString());
                status.setRollbackOnly(); // undo whatever the handler did
                failedId.set(job.id());
                failedAttempts[0] = job.attempts();
            }
            return true;
        });
        if (failedId.get() >= 0) {
            long id = failedId.get();
            int attempts = failedAttempts[0];
            tx.executeWithoutResult(s -> {
                if (attempts + 1 >= MAX_ATTEMPTS) {
                    jdbc.update("delete from jobs where id = ?", id);
                } else {
                    double backoff = Math.min(60, 1 << Math.min(attempts, 5));
                    jdbc.update("update jobs set attempts = attempts + 1, run_at = now() + make_interval(secs => ?) where id = ?", backoff, id);
                }
            });
        }
        return Boolean.TRUE.equals(did);
    }

    /** Returns null when done, or how long to wait before running the same job again. */
    private Duration handle(Job job) {
        switch (job.type()) {
            case "DISPATCH":
                return dispatch.dispatch(UUID.fromString(job.payload().path("order_id").asText()));
            case "EXPIRE_OFFER":
                dispatch.expireOffer(UUID.fromString(job.payload().path("offer_id").asText()));
                return null;
            default:
                log.warn("Unknown job type {}", job.type());
                return null;
        }
    }
}
