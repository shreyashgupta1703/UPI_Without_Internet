package com.demo.upimesh.events;

import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;

public class JdbcProcessedEvents implements ProcessedEvents {

    private final JdbcTemplate jdbc;

    public JdbcProcessedEvents(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean alreadyProcessed(String consumer, String eventId) {
        Integer n = jdbc.queryForObject(
                "select count(*) from processed_events where consumer = ? and event_id = ?", Integer.class, consumer, eventId);
        return n != null && n > 0;
    }

    @Override
    public void markProcessed(String consumer, String eventId, Instant at) {
        jdbc.update("insert into processed_events(consumer, event_id, processed_at) values (?, ?, ?)",
                consumer, eventId, Timestamp.from(at));
    }
}
