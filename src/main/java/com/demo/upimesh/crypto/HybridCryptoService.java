package com.demo.upimesh.crypto;

import com.demo.upimesh.model.PaymentInstruction;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.interfaces.RSAKey;
import java.security.spec.MGF1ParameterSpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;

/**
 * Hybrid encryption (RSA-OAEP-SHA256 key wrap + AES-256-GCM payload).
 * The algorithms are unchanged from the original implementation (they were correct).
 *
 * Hardening added here:
 *  - key id bound into GCM as Additional Authenticated Data, so the id cannot be swapped;
 *  - several server keys (rotation) selected by key id;
 *  - RSA block size derived from the key rather than hard-coded;
 *  - opaque failures: every crypto failure is the same CryptoException (no padding/tag oracle);
 *  - transient key/plaintext buffers are zeroed after use;
 *  - SHA-256 of the ciphertext computed over UTF-8 explicitly (was platform charset).
 *
 * Nonce safety: a FRESH random AES key is generated per packet, so the GCM IV
 * can never repeat under the same key. The IV is additionally random (SecureRandom).
 *
 * Wire format (base64): [ RSA-OAEP(AES key) ][ 12-byte IV ][ AES-GCM ciphertext + 16-byte tag ]
 */
public class HybridCryptoService {

    private static final String RSA_TRANSFORMATION = "RSA/ECB/OAEPWithSHA-256AndMGF1Padding";
    private static final String AES_TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int AES_KEY_BITS = 256;
    private static final int GCM_IV_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;

    private final SecureRandom rng = new SecureRandom();
    private final ObjectMapper json = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private final KeyProvider keys;

    public HybridCryptoService(KeyProvider keys) {
        this.keys = keys;
    }

    /** Encrypt to the server's current key and tag the packet with that key id. */
    public String encrypt(PaymentInstruction instruction) {
        return encrypt(instruction, keys.currentPublicKey(), keys.currentKeyId());
    }

    /** Legacy form: no key id (empty AAD). */
    public String encrypt(PaymentInstruction instruction, PublicKey serverPublicKey) {
        return encrypt(instruction, serverPublicKey, null);
    }

    public String encrypt(PaymentInstruction instruction, PublicKey serverPublicKey, String keyId) {
        byte[] plaintext = null;
        byte[] aesKeyBytes = null;
        try {
            plaintext = json.writeValueAsBytes(instruction);

            KeyGenerator kg = KeyGenerator.getInstance("AES");
            kg.init(AES_KEY_BITS, rng);
            SecretKey aesKey = kg.generateKey();
            aesKeyBytes = aesKey.getEncoded();

            byte[] iv = new byte[GCM_IV_BYTES];
            rng.nextBytes(iv);
            Cipher aes = Cipher.getInstance(AES_TRANSFORMATION);
            aes.init(Cipher.ENCRYPT_MODE, aesKey, new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] aad = KeyRing.aad(keyId);
            if (aad.length > 0) aes.updateAAD(aad);
            byte[] aesCiphertext = aes.doFinal(plaintext);

            Cipher rsa = Cipher.getInstance(RSA_TRANSFORMATION);
            rsa.init(Cipher.ENCRYPT_MODE, serverPublicKey, oaep());
            byte[] wrappedKey = rsa.doFinal(aesKeyBytes);

            ByteBuffer buf = ByteBuffer.allocate(wrappedKey.length + iv.length + aesCiphertext.length);
            buf.put(wrappedKey).put(iv).put(aesCiphertext);
            return Base64.getEncoder().encodeToString(buf.array());
        } catch (Exception e) {
            throw new CryptoException("Encryption failed");
        } finally {
            if (plaintext != null) Arrays.fill(plaintext, (byte) 0);
            if (aesKeyBytes != null) Arrays.fill(aesKeyBytes, (byte) 0);
        }
    }

    public PaymentInstruction decrypt(String base64Ciphertext) {
        return decrypt(base64Ciphertext, null);
    }

    /**
     * @param keyId key id from the packet, or null for legacy packets (then all known keys are tried)
     * @throws PayloadFormatException authentic ciphertext, but the plaintext is not a payment JSON
     * @throws CryptoException        anything else (wrong key, tampering, truncation, bad base64...)
     */
    public PaymentInstruction decrypt(String base64Ciphertext, String keyId) {
        byte[] all;
        try {
            all = Base64.getDecoder().decode(base64Ciphertext);
        } catch (RuntimeException e) {
            throw new CryptoException("Decryption failed");
        }

        List<String> candidates = keyId != null ? List.of(keyId) : keys.decryptKeyIds();
        byte[] aad = KeyRing.aad(keyId);

        byte[] plaintext = null;
        for (String kid : candidates) {
            PrivateKey pk = keys.privateKey(kid).orElse(null);
            if (pk == null) continue;
            try {
                plaintext = decryptWith(pk, all, aad);
                break;
            } catch (Exception ignored) {
                // try next candidate; never reveal which step failed
            }
        }
        if (plaintext == null) throw new CryptoException("Decryption failed");

        try {
            return json.readValue(plaintext, PaymentInstruction.class);
        } catch (Exception e) {
            throw new PayloadFormatException();
        } finally {
            Arrays.fill(plaintext, (byte) 0);
        }
    }

    private byte[] decryptWith(PrivateKey pk, byte[] all, byte[] aad) throws Exception {
        int rsaBytes = (((RSAKey) pk).getModulus().bitLength() + 7) / 8;
        if (all.length < rsaBytes + GCM_IV_BYTES + GCM_TAG_BITS / 8) {
            throw new IllegalArgumentException("short");
        }
        byte[] wrappedKey = new byte[rsaBytes];
        byte[] iv = new byte[GCM_IV_BYTES];
        byte[] aesCiphertext = new byte[all.length - rsaBytes - GCM_IV_BYTES];
        ByteBuffer buf = ByteBuffer.wrap(all);
        buf.get(wrappedKey).get(iv).get(aesCiphertext);

        Cipher rsa = Cipher.getInstance(RSA_TRANSFORMATION);
        rsa.init(Cipher.DECRYPT_MODE, pk, oaep());
        byte[] aesKeyBytes = rsa.doFinal(wrappedKey);
        try {
            Cipher aes = Cipher.getInstance(AES_TRANSFORMATION);
            aes.init(Cipher.DECRYPT_MODE, new SecretKeySpec(aesKeyBytes, "AES"),
                    new GCMParameterSpec(GCM_TAG_BITS, iv));
            if (aad.length > 0) aes.updateAAD(aad);
            return aes.doFinal(aesCiphertext); // verifies the GCM tag
        } finally {
            Arrays.fill(aesKeyBytes, (byte) 0);
        }
    }

    private static OAEPParameterSpec oaep() {
        return new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT);
    }

    /**
     * SHA-256 of the ciphertext: the packet-level idempotency key. This is a HASH
     * (a fingerprint), not encryption. Intermediates can rewrite packetId but
     * cannot forge a different valid ciphertext, so identical deliveries hash identically.
     */
    public String hashCiphertext(String base64Ciphertext) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256")
                    .digest(base64Ciphertext.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable");
        }
    }
}
