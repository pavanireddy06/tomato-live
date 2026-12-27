package com.tomato.live.common;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Append-only audit trail per order; feeds the support assistant's timeline. */
@Component
public class OrderEvents {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public OrderEvents(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public void record(UUID orderId, String type, Map<String, Object> data) {
        try {
            jdbc.update("insert into order_events(order_id, type, data) values (?, ?, ?::jsonb)",
                    orderId, type, mapper.writeValueAsString(data));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    public List<Map<String, Object>> timeline(UUID orderId) {
        return jdbc.queryForList(
                "select type, created_at, data::text as data from order_events where order_id = ? order by id", orderId);
    }
}
