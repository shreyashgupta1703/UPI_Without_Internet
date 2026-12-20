package com.demo.upimesh.events;

import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;

public class JdbcNotificationStore implements NotificationStore {

    private final JdbcTemplate jdbc;

    public JdbcNotificationStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void save(Notification n, Instant at) {
        jdbc.update("insert into payment_notifications(event_id, recipient_vpa, kind, message, created_at) values (?, ?, ?, ?, ?)",
                n.eventId(), n.recipientVpa(), n.kind(), n.message(), Timestamp.from(at));
    }
}
