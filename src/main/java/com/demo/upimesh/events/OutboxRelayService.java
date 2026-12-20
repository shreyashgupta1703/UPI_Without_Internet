package com.demo.upimesh.events;

import org.springframework.transaction.annotation.Transactional;

/** Runs one relay poll inside one database transaction (claim -> send -> mark). */
public class OutboxRelayService {

    private final OutboxRelay relay;

    public OutboxRelayService(OutboxRelay relay) {
        this.relay = relay;
    }

    @Transactional
    public int pollOnce() {
        return relay.pollOnce();
    }
}
