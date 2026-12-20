package com.demo.upimesh.events;

import com.demo.upimesh.core.Masking;
import com.demo.upimesh.model.Transaction;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class PaymentEventPayloadTest {

    @Test
    void the_event_payload_contains_no_secrets_and_round_trips() throws Exception {
        Transaction tx = Transaction.authenticated("a".repeat(64), "alice@demo", "bob@demo", new BigDecimal("100.00"),
                Instant.now(), "bridge-1", 1, "11111111-2222-3333-4444-555555555555", "fp-secret", "pkt-secret", "k1-secret");
        PaymentEvent e = PaymentEvent.of(PaymentEvent.SETTLED, tx.getId() == null ? withId(tx) : tx);
        String json = new ObjectMapper().writeValueAsString(e);
        for (String secret : new String[]{"aaaaaaaa", "signature", "ciphertext", "nonce", "fp-secret", "pkt-secret", "k1-secret", "privateKey"}) {
            assertFalse(json.contains(secret), "event must not contain '" + secret + "': " + json);
        }
        PaymentEvent back = new ObjectMapper().readValue(json, PaymentEvent.class);
        assertEquals(e, back);
        assertEquals(36, e.eventId().length());
    }

    private static Transaction withId(Transaction tx) throws Exception {
        var f = Transaction.class.getDeclaredField("id");
        f.setAccessible(true);
        f.set(tx, 42L);
        return tx;
    }

    @Test
    void masking_hides_most_of_an_identifier() {
        assertEquals("a***e@demo", Masking.maskVpa("alice@demo"));
        assertEquals("b***@x", Masking.maskVpa("bo@x"));
        assertEquals("***", Masking.maskVpa("nonsense"));
        assertEquals("***", Masking.maskVpa(null));
        assertEquals("abcdef012345", Masking.abbreviateHash("abcdef0123456789"));
        assertEquals("-", Masking.abbreviateHash(null));
    }
}
