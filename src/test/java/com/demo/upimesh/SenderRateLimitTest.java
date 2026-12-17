package com.demo.upimesh;

import com.demo.upimesh.model.Account;
import com.demo.upimesh.service.BridgeIngestionService;
import com.demo.upimesh.service.BridgeIngestionService.IngestResult;
import com.demo.upimesh.service.DemoService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.math.BigDecimal;

import static com.demo.upimesh.TestFixtures.newAccount;
import static org.junit.jupiter.api.Assertions.*;

/** Per-account payment limit: applies only to AUTHENTICATED senders, and only that sender is throttled. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:senderlimit;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
        "upi.ratelimit.per-sender-per-minute=2"})
class SenderRateLimitTest {

    @Autowired private DemoService demo;
    @Autowired private BridgeIngestionService bridge;

    @Test
    void third_payment_in_a_minute_from_one_account_is_rate_limited_but_others_are_not() {
        Account a = newAccount(demo, "alice", "1000.00"), b = newAccount(demo, "bob", "1000.00");
        for (int i = 0; i < 2; i++) {
            assertEquals("SETTLED", bridge.ingest(demo.createPacket(a.getVpa(), b.getVpa(), new BigDecimal("1.00"), null, 5), "n", 1).outcome());
        }
        IngestResult limited = bridge.ingest(demo.createPacket(a.getVpa(), b.getVpa(), new BigDecimal("1.00"), null, 5), "n", 1);
        assertEquals("RATE_LIMITED", limited.outcome());
        assertNotNull(limited.retryAfterSeconds());
        assertTrue(limited.retryAfterSeconds() > 0);

        assertEquals("SETTLED", bridge.ingest(demo.createPacket(b.getVpa(), a.getVpa(), new BigDecimal("1.00"), null, 5), "n", 1).outcome(),
                "a different account has its own budget");
    }
}
