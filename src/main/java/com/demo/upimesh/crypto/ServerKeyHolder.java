package com.demo.upimesh.crypto;

import com.demo.upimesh.config.SecuritySettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.security.PrivateKey;
import java.security.PublicKey;
import java.util.List;
import java.util.Optional;

/**
 * Spring wrapper around KeyRing. Keys come from configuration:
 *   UPI_SERVER_KEY_ID, UPI_SERVER_PRIVATE_KEY (base64 PKCS#8), UPI_RETIRED_PRIVATE_KEYS.
 *
 * In dev (UPI_ENV=dev, the default) a missing key => an EPHEMERAL key is generated and a
 * warning is logged. In prod (UPI_ENV=prod) a missing key aborts startup.
 * The private key is intentionally NOT exposed by any getter.
 */
@Component
public class ServerKeyHolder implements KeyProvider {

    private static final Logger log = LoggerFactory.getLogger(ServerKeyHolder.class);

    private final KeyRing ring;

    public ServerKeyHolder(SecuritySettings settings,
                           @Value("${upi.crypto.key-id:k1}") String keyId,
                           @Value("${upi.crypto.private-key:}") String privateKey,
                           @Value("${upi.crypto.retired-keys:}") String retiredKeys) {
        this.ring = KeyRing.load(settings.isProduction(), keyId, privateKey, retiredKeys);
        boolean ephemeral = privateKey == null || privateKey.isBlank();
        if (ephemeral) {
            log.warn("event=key_loaded source=EPHEMERAL keyId={} fingerprint={} - packets will not survive a restart; "
                    + "set UPI_SERVER_PRIVATE_KEY for any persistent deployment", keyId, ring.currentPublicKeyFingerprint());
        } else {
            log.info("event=key_loaded source=CONFIG keyId={} fingerprint={} retiredKeys={}",
                    keyId, ring.currentPublicKeyFingerprint(), ring.decryptKeyIds().size() - 1);
        }
    }

    public PublicKey getPublicKey() { return ring.currentPublicKey(); }
    public String getPublicKeyBase64() { return ring.currentPublicKeyBase64(); }
    public String getKeyId() { return ring.currentKeyId(); }

    @Override public String currentKeyId() { return ring.currentKeyId(); }
    @Override public PublicKey currentPublicKey() { return ring.currentPublicKey(); }
    @Override public Optional<PrivateKey> privateKey(String keyId) { return ring.privateKey(keyId); }
    @Override public List<String> decryptKeyIds() { return ring.decryptKeyIds(); }
}
