package com.demo.upimesh.events;

import java.time.Instant;

public interface NotificationStore {
    void save(Notification notification, Instant at);
}
