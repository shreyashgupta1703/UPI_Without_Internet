package com.demo.upimesh.crypto;

/**
 * Where the server's RSA key material comes from. THIS is the replaceable seam for key management:
 *
 *   EnvKeyMaterialSource    development, tests and simple deployments: the key is an environment variable
 *   VaultKeyMaterialSource  production: the key lives in HashiCorp Vault (KV v2) and is fetched over TLS
 *   (a KMS-backed source, e.g. AWS KMS decrypting a wrapped key, is another implementation of this interface)
 *
 * Everything downstream (KeyRing, HybridCryptoService) is unchanged by the choice of source.
 */
public interface KeyMaterialSource {
    /** @throws KeyManagementException if the material cannot be obtained (message contains no secrets) */
    KeyMaterial load();

    /** Short label for logs, e.g. "env" or "vault". */
    String name();
}
