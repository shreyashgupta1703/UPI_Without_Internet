package com.demo.upimesh.crypto;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.util.*;
import java.util.regex.Pattern;

/**
 * The server's RSA keys, loaded from configuration (never from source).
 *
 * KEY VERSIONING / ROTATION: every key has an id (e.g. "k1"). Senders put the
 * id in the packet and it is bound into the AES-GCM AAD. To rotate: generate
 * k2, set it as the current key, and move k1 to the retired list. Packets
 * still in flight under k1 keep decrypting; new packets use k2; once the max
 * packet age has elapsed, k1 can be deleted.
 *
 * The public key is derived from the private CRT key, so only ONE secret is
 * configured per key. Error messages never contain key material.
 */
public final class KeyRing implements KeyProvider {

    private static final Pattern KEY_ID = Pattern.compile("^[A-Za-z0-9_-]{1,32}$");
    private static final int MIN_RSA_BITS = 2048;

    private final String currentId;
    private final PublicKey currentPublic;
    private final Map<String, PrivateKey> privateKeys; // insertion order: current first

    private KeyRing(String currentId, PublicKey currentPublic, Map<String, PrivateKey> privateKeys) {
        this.currentId = currentId;
        this.currentPublic = currentPublic;
        this.privateKeys = Collections.unmodifiableMap(privateKeys);
    }

    /**
     * @param production          true => a configured private key is mandatory (fail fast, never auto-generate)
     * @param currentKeyId        id of the current key
     * @param currentPrivateB64   base64 PKCS#8 RSA private key; blank allowed only when !production
     * @param retiredSpec         optional "kid:base64pkcs8,kid2:base64pkcs8" of keys kept only for decryption
     */
    public static KeyRing load(boolean production, String currentKeyId,
                               String currentPrivateB64, String retiredSpec) {
        requireKeyId(currentKeyId);
        Map<String, PrivateKey> keys = new LinkedHashMap<>();
        PublicKey currentPublic;

        if (currentPrivateB64 == null || currentPrivateB64.isBlank()) {
            if (production) {
                throw new IllegalStateException("UPI_SERVER_PRIVATE_KEY is required in production");
            }
            KeyPair ephemeral = generateRsa(2048);
            keys.put(currentKeyId, ephemeral.getPrivate());
            currentPublic = ephemeral.getPublic();
        } else {
            RSAPrivateCrtKey parsed = parsePrivate(currentKeyId, currentPrivateB64.trim());
            keys.put(currentKeyId, parsed);
            currentPublic = derivePublic(parsed);
        }

        if (retiredSpec != null && !retiredSpec.isBlank()) {
            for (String entry : retiredSpec.split(",")) {
                String e = entry.trim();
                if (e.isEmpty()) continue;
                int idx = e.indexOf(':');
                if (idx <= 0) throw new IllegalStateException("Retired key entries must look like kid:base64");
                String kid = e.substring(0, idx);
                requireKeyId(kid);
                if (keys.containsKey(kid)) throw new IllegalStateException("Duplicate key id '" + kid + "'");
                keys.put(kid, parsePrivate(kid, e.substring(idx + 1).trim()));
            }
        }
        return new KeyRing(currentKeyId, currentPublic, keys);
    }

    public static KeyPair generateRsa(int bits) {
        try {
            KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
            gen.initialize(bits);
            return gen.generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("RSA is not available in this JVM");
        }
    }

    public static String encodePrivate(PrivateKey key) {
        return Base64.getEncoder().encodeToString(key.getEncoded());
    }

    public static PublicKey derivePublic(RSAPrivateCrtKey key) {
        try {
            return KeyFactory.getInstance("RSA")
                    .generatePublic(new RSAPublicKeySpec(key.getModulus(), key.getPublicExponent()));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Cannot derive public key");
        }
    }

    private static RSAPrivateCrtKey parsePrivate(String kid, String b64) {
        try {
            byte[] der = Base64.getDecoder().decode(b64);
            PrivateKey k = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
            if (!(k instanceof RSAPrivateCrtKey crt)) {
                throw new IllegalStateException("Key '" + kid + "' must be an RSA CRT private key");
            }
            BigInteger n = crt.getModulus();
            if (n.bitLength() < MIN_RSA_BITS) {
                throw new IllegalStateException("Key '" + kid + "' is shorter than " + MIN_RSA_BITS + " bits");
            }
            return crt;
        } catch (IllegalStateException e) {
            throw e;
        } catch (GeneralSecurityException | RuntimeException e) {
            // Deliberately no cause and no input echoed: key material must never reach logs.
            throw new IllegalStateException("Invalid RSA private key encoding for key id '" + kid + "': expected base64 of a PKCS#8 DER "
                    + "key (convert with: openssl pkcs8 -topk8 -nocrypt -outform DER)");
        }
    }

    private static void requireKeyId(String kid) {
        if (kid == null || !KEY_ID.matcher(kid).matches()) {
            throw new IllegalStateException("Key ids must match " + KEY_ID.pattern());
        }
    }

    @Override public String currentKeyId() { return currentId; }
    @Override public PublicKey currentPublicKey() { return currentPublic; }
    @Override public Optional<PrivateKey> privateKey(String keyId) { return Optional.ofNullable(privateKeys.get(keyId)); }
    @Override public List<String> decryptKeyIds() { return List.copyOf(privateKeys.keySet()); }

    public String currentPublicKeyBase64() {
        return Base64.getEncoder().encodeToString(currentPublic.getEncoded());
    }

    /** Short SHA-256 fingerprint of the current PUBLIC key - safe to log. */
    public String currentPublicKeyFingerprint() {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(currentPublic.getEncoded());
            return HexFormat.of().formatHex(d, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable");
        }
    }

    static byte[] aad(String keyId) {
        return keyId == null ? new byte[0] : keyId.getBytes(StandardCharsets.UTF_8);
    }
}
