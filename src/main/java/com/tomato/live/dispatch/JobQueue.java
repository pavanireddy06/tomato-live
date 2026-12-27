package com.tomato.live.dispatch;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Enqueue side of the Postgres-backed queue. Inserts join the caller's transaction, so a job exists iff its cause committed. */
@Component
public class JobQueue {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public JobQueue(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public void enqueue(String type, Map<String, Object> payload, Instant runAt) {
        String json;
        try {
            json = mapper.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        if (runAt == null) {
            jdbc.update("insert into jobs(type, payload) values (?, ?::jsonb)", type, json);
        } else {
            jdbc.update("insert into jobs(type, payload, run_at) values (?, ?::jsonb, ?)", type, json, Timestamp.from(runAt));
        }
    }

    public void dispatch(UUID orderId) {
        enqueue("DISPATCH", Map.of("order_id", orderId.toString()), null);
    }
}
