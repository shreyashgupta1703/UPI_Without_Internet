package com.demo.upimesh.crypto;

import java.security.PrivateKey;
import java.security.PublicKey;
import java.util.List;
import java.util.Optional;

/** Source of the server's RSA keys, addressed by key id so keys can be rotated. */
public interface KeyProvider {
    String currentKeyId();
    PublicKey currentPublicKey();
    Optional<PrivateKey> privateKey(String keyId);
    /** Key ids to try when a legacy packet carries no key id; current key first. */
    List<String> decryptKeyIds();
}
