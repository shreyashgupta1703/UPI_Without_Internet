package com.demo.upimesh.crypto;

import com.demo.upimesh.core.PaymentSigner;
import com.demo.upimesh.model.PaymentInstruction;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.security.KeyPair;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Cryptography: AES-256-GCM payload + RSA-OAEP-SHA256 key wrap. */
class HybridCryptoServiceTest {

    private static KeyRing ring;
    private static HybridCryptoService crypto;
    private static final int RSA_BYTES = 256; // 2048-bit key

    @BeforeAll
    static void init() {
        ring = KeyRing.load(false, "k1", null, null);
        crypto = new HybridCryptoService(ring);
    }

    private static PaymentInstruction instruction() {
        PaymentInstruction p = new PaymentInstruction("alice@demo", "bob@demo", new BigDecimal("42.00"),
                null, UUID.randomUUID().toString(), System.currentTimeMillis());
        p.setSignature(PaymentSigner.sign(p, PaymentSigner.generateKeyPair().getPrivate()));
        return p;
    }

    @Test
    void encrypt_then_decrypt_round_trips_every_field() {
        PaymentInstruction in = instruction();
        PaymentInstruction out = crypto.decrypt(crypto.encrypt(in), "k1");
        assertEquals(in.getSenderVpa(), out.getSenderVpa());
        assertEquals(in.getReceiverVpa(), out.getReceiverVpa());
        assertEquals(0, in.getAmount().compareTo(out.getAmount()));
        assertEquals(in.getNonce(), out.getNonce());
        assertEquals(in.getSignedAt(), out.getSignedAt());
        assertEquals(in.getSignature(), out.getSignature());
    }

    @Test
    void ciphertext_does_not_contain_plaintext() {
        byte[] raw = Base64.getDecoder().decode(crypto.encrypt(instruction()));
        String asText = new String(raw, java.nio.charset.StandardCharsets.ISO_8859_1);
        assertFalse(asText.contains("alice@demo"));
        assertFalse(asText.contains("bob@demo"));
    }

    @Test
    void flipping_a_bit_anywhere_is_detected() {
        byte[] raw = Base64.getDecoder().decode(crypto.encrypt(instruction()));
        int[] positions = {
                0, 10, RSA_BYTES - 1,                       // wrapped AES key
                RSA_BYTES, RSA_BYTES + 5, RSA_BYTES + 11,   // IV
                RSA_BYTES + 12, RSA_BYTES + 20,             // GCM ciphertext body
                raw.length - 17, raw.length - 1             // last body byte / GCM tag
        };
        for (int pos : positions) {
            byte[] tampered = raw.clone();
            tampered[pos] ^= 0x01;
            String b64 = Base64.getEncoder().encodeToString(tampered);
            assertThrows(CryptoException.class, () -> crypto.decrypt(b64, "k1"), "flip at byte " + pos);
        }
    }

    @Test
    void truncated_and_garbage_input_is_rejected_with_opaque_errors() {
        String good = crypto.encrypt(instruction());
        byte[] raw = Base64.getDecoder().decode(good);
        for (String bad : new String[]{
                "", "not base64 !!!", Base64.getEncoder().encodeToString(Arrays.copyOf(raw, 100)),
                Base64.getEncoder().encodeToString(Arrays.copyOf(raw, raw.length - 1)),
                Base64.getEncoder().encodeToString(new byte[RSA_BYTES + 28])}) {
            CryptoException e = assertThrows(CryptoException.class, () -> crypto.decrypt(bad, "k1"));
            assertEquals("Decryption failed", e.getMessage(), "message must not reveal which check failed");
        }
    }

    @Test
    void wrong_server_key_cannot_decrypt() {
        KeyRing other = KeyRing.load(false, "k1", null, null);
        String ct = crypto.encrypt(instruction());
        assertThrows(CryptoException.class, () -> new HybridCryptoService(other).decrypt(ct, "k1"));
    }

    @Test
    void key_id_is_authenticated_so_it_cannot_be_swapped() {
        String ct = crypto.encrypt(instruction(), ring.currentPublicKey(), "other-id");
        assertThrows(CryptoException.class, () -> crypto.decrypt(ct, "k1"), "AAD mismatch must fail the GCM tag");
        assertNotNull(crypto.decrypt(crypto.encrypt(instruction(), ring.currentPublicKey(), "k1"), "k1"));
    }

    @Test
    void iv_and_ciphertext_never_repeat_even_for_identical_plaintext() {
        PaymentInstruction p = instruction();
        Set<String> ivs = new HashSet<>();
        Set<String> cts = new HashSet<>();
        Set<String> wrappedKeys = new HashSet<>();
        int n = 500;
        for (int i = 0; i < n; i++) {
            String ct = crypto.encrypt(p);
            byte[] raw = Base64.getDecoder().decode(ct);
            ivs.add(Base64.getEncoder().encodeToString(Arrays.copyOfRange(raw, RSA_BYTES, RSA_BYTES + 12)));
            wrappedKeys.add(Base64.getEncoder().encodeToString(Arrays.copyOfRange(raw, 0, RSA_BYTES)));
            cts.add(ct);
        }
        assertEquals(n, ivs.size(), "GCM IV must be unique per message");
        assertEquals(n, cts.size());
        assertEquals(n, wrappedKeys.size(), "a fresh AES key per packet (OAEP is also randomized)");
    }

    @Test
    void key_rotation_old_packets_still_decrypt_and_new_ones_use_new_key() {
        KeyRing k1 = KeyRing.load(false, "k1", null, null);
        String oldCt = new HybridCryptoService(k1).encrypt(instruction()); // tagged k1

        KeyRing k2 = KeyRing.load(false, "k2", null,
                "k1:" + KeyRing.encodePrivate(k1.privateKey("k1").orElseThrow()));
        HybridCryptoService rotated = new HybridCryptoService(k2);

        assertNotNull(rotated.decrypt(oldCt, "k1"), "in-flight packet under the retired key");
        String newCt = rotated.encrypt(instruction());
        assertNotNull(rotated.decrypt(newCt, "k2"));
        assertThrows(CryptoException.class, () -> new HybridCryptoService(k1).decrypt(newCt, "k2"),
                "old deployment has no k2 private key");
    }

    @Test
    void legacy_packets_without_key_id_decrypt_by_trying_known_keys() {
        KeyRing k1 = KeyRing.load(false, "k1", null, null);
        String legacy = new HybridCryptoService(k1).encrypt(instruction(), k1.currentPublicKey()); // no kid
        KeyRing k2 = KeyRing.load(false, "k2", null,
                "k1:" + KeyRing.encodePrivate(k1.privateKey("k1").orElseThrow()));
        assertNotNull(new HybridCryptoService(k2).decrypt(legacy));
    }

    @Test
    void authentic_ciphertext_with_non_json_plaintext_is_a_payload_format_error() throws Exception {
        // A VALID packet (correct RSA-OAEP wrap, correct GCM tag, correct AAD) whose plaintext is garbage.
        String ct = rawPacket("this is definitely not json".getBytes(java.nio.charset.StandardCharsets.UTF_8), "k1");
        assertThrows(PayloadFormatException.class, () -> crypto.decrypt(ct, "k1"));
        // and it is still a CryptoException for callers that catch the base type
        assertThrows(CryptoException.class, () -> crypto.decrypt(ct, "k1"));
    }

    /** Independent re-implementation of the wire format, to build packets with arbitrary plaintext. */
    private static String rawPacket(byte[] plaintext, String kid) throws Exception {
        javax.crypto.KeyGenerator kg = javax.crypto.KeyGenerator.getInstance("AES");
        kg.init(256);
        javax.crypto.SecretKey aesKey = kg.generateKey();
        byte[] iv = new byte[12];
        new java.security.SecureRandom().nextBytes(iv);
        javax.crypto.Cipher aes = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
        aes.init(javax.crypto.Cipher.ENCRYPT_MODE, aesKey, new javax.crypto.spec.GCMParameterSpec(128, iv));
        aes.updateAAD(kid.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        byte[] body = aes.doFinal(plaintext);
        javax.crypto.Cipher rsa = javax.crypto.Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding");
        rsa.init(javax.crypto.Cipher.ENCRYPT_MODE, ring.currentPublicKey(), new javax.crypto.spec.OAEPParameterSpec(
                "SHA-256", "MGF1", java.security.spec.MGF1ParameterSpec.SHA256, javax.crypto.spec.PSource.PSpecified.DEFAULT));
        byte[] wrapped = rsa.doFinal(aesKey.getEncoded());
        java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(wrapped.length + iv.length + body.length);
        buf.put(wrapped).put(iv).put(body);
        return Base64.getEncoder().encodeToString(buf.array());
    }

    @Test
    void failure_messages_never_contain_payload_or_key_material() {
        PaymentInstruction p = instruction();
        String ct = crypto.encrypt(p);
        byte[] raw = Base64.getDecoder().decode(ct);
        raw[raw.length - 1] ^= 1;
        CryptoException e = assertThrows(CryptoException.class,
                () -> crypto.decrypt(Base64.getEncoder().encodeToString(raw), "k1"));
        String msg = String.valueOf(e.getMessage());
        assertFalse(msg.contains("alice") || msg.contains(p.getNonce()));
        assertNull(e.getCause(), "no wrapped internal exception that could be logged/serialised");
    }

    @Test
    void ciphertext_hash_is_stable_sha256_hex() {
        String h = crypto.hashCiphertext("abc");
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", h);
    }
}
