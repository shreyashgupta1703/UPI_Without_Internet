package com.demo.upimesh.config;

import com.demo.upimesh.crypto.ServerKeyHolder;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.concurrent.TimeUnit;

/** Periodically re-reads the key material from the secret store so a rotation is picked up without a restart. */
public class KeyRefreshScheduler {

    private final ServerKeyHolder keys;

    public KeyRefreshScheduler(ServerKeyHolder keys) {
        this.keys = keys;
    }

    @Scheduled(fixedDelayString = "${upi.crypto.refresh-seconds:300}",
            initialDelayString = "${upi.crypto.refresh-seconds:300}", timeUnit = TimeUnit.SECONDS)
    public void refresh() {
        keys.refresh();
    }
}
