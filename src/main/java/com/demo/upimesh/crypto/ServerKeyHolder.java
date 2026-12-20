package com.demo.upimesh.crypto;

import com.demo.upimesh.config.SecuritySettings;
import com.demo.upimesh.core.OpsMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * Spring wrapper that chooses the key source from configuration (upi.crypto.provider):
 *
 *   env   (default; dev and tests)  UPI_SERVER_KEY_ID, UPI_SERVER_PRIVATE_KEY, UPI_RETIRED_PRIVATE_KEYS
 *   vault (production)              VAULT_ADDR, VAULT_TOKEN or VAULT_ROLE_ID + VAULT_SECRET_ID, UPI_VAULT_KEY_PATH
 *
 * In dev a missing key produces an EPHEMERAL key and a loud warning; in prod a missing key aborts startup.
 * The private key is intentionally NOT exposed by any getter, and nothing here logs key material.
 */
@Component
public class ServerKeyHolder implements KeyProvider {

    private static final Logger log = LoggerFactory.getLogger(ServerKeyHolder.class);

    private final RefreshableKeyProvider keys;

    public ServerKeyHolder(SecuritySettings settings, OpsMetrics metrics,
                           @Value("${upi.crypto.provider:env}") String provider,
                           @Value("${upi.crypto.key-id:k1}") String keyId,
                           @Value("${upi.crypto.private-key:}") String privateKey,
                           @Value("${upi.crypto.retired-keys:}") String retiredKeys,
                           @Value("${upi.crypto.vault.address:}") String vaultAddress,
                           @Value("${upi.crypto.vault.path:secret/data/upi-mesh/server-keys}") String vaultPath,
                           @Value("${upi.crypto.vault.token:}") String vaultToken,
                           @Value("${upi.crypto.vault.role-id:}") String vaultRoleId,
                           @Value("${upi.crypto.vault.secret-id:}") String vaultSecretId,
                           @Value("${upi.crypto.vault.namespace:}") String vaultNamespace,
                           @Value("${upi.crypto.vault.timeout-ms:3000}") long vaultTimeoutMs) {
        KeyMaterialSource source;
        if ("vault".equalsIgnoreCase(provider)) {
            source = new VaultKeyMaterialSource(new VaultKeyMaterialSource.Config(vaultAddress, vaultPath, vaultToken,
                    vaultRoleId, vaultSecretId, vaultNamespace, Duration.ofMillis(vaultTimeoutMs), settings.isProduction()));
        } else {
            source = new EnvKeyMaterialSource(keyId, privateKey, retiredKeys);
            if (privateKey == null || privateKey.isBlank()) {
                log.warn("event=key_source source=env material=EPHEMERAL - a throw-away key will be generated; packets will "
                        + "not survive a restart. Set UPI_SERVER_PRIVATE_KEY (or use the vault provider) for any persistent deployment");
            } else if (settings.isProduction()) {
                log.warn("event=key_source source=env environment=prod - the private key is an environment variable; "
                        + "prefer upi.crypto.provider=vault (or a KMS-backed source) for production");
            }
        }
        this.keys = new RefreshableKeyProvider(source, settings.isProduction(), metrics);
        log.info("event=key_loaded source={} keyId={} fingerprint={} decryptKeys={}", keys.sourceName(),
                keys.currentKeyId(), keys.currentPublicKeyFingerprint(), keys.decryptKeyIds().size());
    }

    /** Called periodically when the key source can change at runtime (vault). */
    public void refresh() { keys.refresh(); }

    public PublicKey getPublicKey() { return keys.currentPublicKey(); }
    public String getPublicKeyBase64() { return keys.currentPublicKeyBase64(); }
    public String getKeyId() { return keys.currentKeyId(); }

    @Override public String currentKeyId() { return keys.currentKeyId(); }
    @Override public PublicKey currentPublicKey() { return keys.currentPublicKey(); }
    @Override public Optional<PrivateKey> privateKey(String keyId) { return keys.privateKey(keyId); }
    @Override public List<String> decryptKeyIds() { return keys.decryptKeyIds(); }
}
