package com.demo.upimesh.crypto;

import com.demo.upimesh.core.OpsMetrics;
import com.demo.upimesh.core.PaymentSigner;
import com.demo.upimesh.model.PaymentInstruction;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** Key rotation without restart, and what happens when the secret store misbehaves. */
class RefreshableKeyProviderTest {

    static final class MutableSource implements KeyMaterialSource {
        final AtomicReference<KeyMaterial> material = new AtomicReference<>();
        volatile boolean failing = false;
        @Override public KeyMaterial load() {
            if (failing) throw new KeyManagementException("secret store unavailable");
            return material.get();
        }
        @Override public String name() { return "test"; }
    }

    private final KeyPair k1 = KeyRing.generateRsa(2048);
    private final KeyPair k2 = KeyRing.generateRsa(2048);
    private final OpsMetrics metrics = new OpsMetrics();

    private String b64(KeyPair kp) { return KeyRing.encodePrivate(kp.getPrivate()); }

    private PaymentInstruction instruction() {
        PaymentInstruction p = new PaymentInstruction("alice@demo", "bob@demo", new BigDecimal("5.00"), null,
                UUID.randomUUID().toString(), System.currentTimeMillis());
        p.setSignature(PaymentSigner.sign(p, PaymentSigner.generateKeyPair().getPrivate()));
        return p;
    }

    @Test
    void the_first_load_must_succeed_or_the_application_does_not_start() {
        MutableSource src = new MutableSource();
        src.failing = true;
        assertThrows(KeyManagementException.class, () -> new RefreshableKeyProvider(src, true, metrics));
        src.failing = false;
        src.material.set(new KeyMaterial("k1", "", ""));
        assertThrows(IllegalStateException.class, () -> new RefreshableKeyProvider(src, true, metrics),
                "production never generates a key: a blank key is a startup failure");
    }

    @Test
    void rotation_is_picked_up_without_restart_and_in_flight_packets_still_decrypt() {
        MutableSource src = new MutableSource();
        src.material.set(new KeyMaterial("k1", b64(k1), ""));
        RefreshableKeyProvider keys = new RefreshableKeyProvider(src, true, metrics);
        HybridCryptoService crypto = new HybridCryptoService(keys);

        String sentBeforeRotation = crypto.encrypt(instruction());            // encrypted to k1, tagged "k1"
        assertEquals("k1", keys.currentKeyId());

        // operator rotates: k2 becomes current, k1 is retired (kept only to decrypt)
        src.material.set(new KeyMaterial("k2", b64(k2), "k1:" + b64(k1)));
        assertTrue(keys.refresh(), "a changed current key id is reported as a rotation");

        assertEquals("k2", keys.currentKeyId());
        assertNotNull(crypto.decrypt(sentBeforeRotation, "k1"), "packets in flight under the retired key are not lost");
        String sentAfter = crypto.encrypt(instruction());
        assertNotNull(crypto.decrypt(sentAfter, "k2"));
        assertEquals(1L, metrics.snapshot().get("keys.rotated"));

        // later the retired key is removed: packets under it can no longer be decrypted
        src.material.set(new KeyMaterial("k2", b64(k2), ""));
        keys.refresh();
        assertThrows(CryptoException.class, () -> crypto.decrypt(sentBeforeRotation, "k1"));
        assertNotNull(crypto.decrypt(sentAfter, "k2"));
    }

    @Test
    void a_failing_secret_store_keeps_the_old_keys_and_recovers_later() {
        MutableSource src = new MutableSource();
        src.material.set(new KeyMaterial("k1", b64(k1), ""));
        RefreshableKeyProvider keys = new RefreshableKeyProvider(src, true, metrics);
        HybridCryptoService crypto = new HybridCryptoService(keys);
        String packet = crypto.encrypt(instruction());

        src.failing = true;
        assertFalse(keys.refresh());
        assertEquals("k1", keys.currentKeyId(), "payments keep working during a Vault outage");
        assertNotNull(crypto.decrypt(packet, "k1"));
        assertEquals(1L, metrics.snapshot().get("keys.refresh_failed"));

        src.failing = false;
        src.material.set(new KeyMaterial("k2", b64(k2), "k1:" + b64(k1)));
        assertTrue(keys.refresh());
        assertEquals("k2", keys.currentKeyId());
    }

    @Test
    void a_corrupt_secret_never_replaces_working_keys() {
        MutableSource src = new MutableSource();
        src.material.set(new KeyMaterial("k1", b64(k1), ""));
        RefreshableKeyProvider keys = new RefreshableKeyProvider(src, true, metrics);

        src.material.set(new KeyMaterial("k2", "not-a-valid-key", ""));      // operator typo
        assertFalse(keys.refresh());
        src.material.set(new KeyMaterial("k2", "", ""));                      // empty in production
        assertFalse(keys.refresh());
        src.material.set(new KeyMaterial("k2", b64(KeyRing.generateRsa(1024)), ""));   // too weak
        assertFalse(keys.refresh());
        assertEquals("k1", keys.currentKeyId());
        assertEquals(3L, metrics.snapshot().get("keys.refresh_failed"));
    }

    @Test
    void refreshing_unchanged_material_is_not_a_rotation() {
        MutableSource src = new MutableSource();
        src.material.set(new KeyMaterial("k1", b64(k1), ""));
        RefreshableKeyProvider keys = new RefreshableKeyProvider(src, true, metrics);
        assertFalse(keys.refresh());
        assertEquals(1L, metrics.snapshot().get("keys.refresh_ok"));
        assertNull(metrics.snapshot().get("keys.rotated"));
    }

    @Test
    void decrypting_while_keys_are_being_swapped_never_fails() throws Exception {
        MutableSource src = new MutableSource();
        KeyMaterial before = new KeyMaterial("k1", b64(k1), "");
        KeyMaterial after = new KeyMaterial("k2", b64(k2), "k1:" + b64(k1));
        src.material.set(before);
        RefreshableKeyProvider keys = new RefreshableKeyProvider(src, true, metrics);
        HybridCryptoService crypto = new HybridCryptoService(keys);
        String packet = crypto.encrypt(instruction());   // under k1; k1 is present in BOTH states

        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> readers = new ArrayList<>();
        for (int t = 0; t < 8; t++) {
            readers.add(pool.submit(() -> {
                go.await();
                int ok = 0;
                for (int i = 0; i < 150; i++) { assertNotNull(crypto.decrypt(packet, "k1")); ok++; }
                return ok;
            }));
        }
        go.countDown();
        for (int i = 0; i < 40; i++) { src.material.set(i % 2 == 0 ? after : before); keys.refresh(); }
        for (Future<Integer> f : readers) assertEquals(150, f.get(60, TimeUnit.SECONDS));
        pool.shutdownNow();
    }
}
