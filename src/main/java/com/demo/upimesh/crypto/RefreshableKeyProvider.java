package com.demo.upimesh.crypto;

import com.demo.upimesh.core.OpsMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.PrivateKey;
import java.security.PublicKey;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The KeyProvider the application actually uses. It wraps a KeyMaterialSource and swaps in a freshly loaded KeyRing
 * on refresh(), which makes KEY ROTATION possible WITHOUT a restart:
 *
 *   operator writes a new current key (and moves the old one to retired_keys) in the secret store
 *   -> within upi.crypto.refresh-seconds every instance loads it
 *   -> new packets use the new key; in-flight packets under the retired key still decrypt.
 *
 * Failure policy: the FIRST load must succeed (the application refuses to start without keys). A later refresh that
 * fails (Vault down, malformed secret) keeps the previous KeyRing and is counted/logged, so a secret-store outage
 * never takes payments down.
 */
public final class RefreshableKeyProvider implements KeyProvider {

    private static final Logger log = LoggerFactory.getLogger(RefreshableKeyProvider.class);

    private final KeyMaterialSource source;
    private final boolean production;
    private final OpsMetrics metrics;
    private final AtomicReference<KeyRing> ring = new AtomicReference<>();

    public RefreshableKeyProvider(KeyMaterialSource source, boolean production, OpsMetrics metrics) {
        this.source = source;
        this.production = production;
        this.metrics = metrics;
        ring.set(load());                       // fail fast
    }

    private KeyRing load() {
        KeyMaterial m = source.load();
        return KeyRing.load(production, m.currentKeyId(), m.currentPrivateKeyBase64(), m.retiredKeysSpec());
    }

    /** @return true if the current key id changed (a rotation was picked up) */
    public boolean refresh() {
        try {
            KeyRing next = load();
            KeyRing previous = ring.getAndSet(next);
            metrics.increment("keys.refresh_ok");
            boolean rotated = !previous.currentKeyId().equals(next.currentKeyId());
            if (rotated) {
                metrics.increment("keys.rotated");
                log.info("event=key_rotated source={} oldKeyId={} newKeyId={} fingerprint={}", source.name(),
                        previous.currentKeyId(), next.currentKeyId(), next.currentPublicKeyFingerprint());
            }
            return rotated;
        } catch (RuntimeException e) {
            metrics.increment("keys.refresh_failed");
            log.error("event=key_refresh_failed source={} errorClass={} - keeping the previously loaded keys",
                    source.name(), e.getClass().getSimpleName());
            return false;
        }
    }

    public String sourceName() { return source.name(); }
    public String currentPublicKeyBase64() { return ring.get().currentPublicKeyBase64(); }
    public String currentPublicKeyFingerprint() { return ring.get().currentPublicKeyFingerprint(); }

    @Override public String currentKeyId() { return ring.get().currentKeyId(); }
    @Override public PublicKey currentPublicKey() { return ring.get().currentPublicKey(); }
    @Override public Optional<PrivateKey> privateKey(String keyId) { return ring.get().privateKey(keyId); }
    @Override public List<String> decryptKeyIds() { return ring.get().decryptKeyIds(); }
}
