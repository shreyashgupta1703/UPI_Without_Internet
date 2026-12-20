package com.demo.upimesh.crypto;

import org.junit.jupiter.api.Test;

import java.security.KeyPair;

import static org.junit.jupiter.api.Assertions.*;

/** KEY / SECRET MANAGEMENT: fail-safe loading and no secret leakage in errors. */
class KeyRingTest {

    @Test
    void production_without_a_configured_key_refuses_to_start() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> KeyRing.load(true, "k1", "", null));
        assertTrue(e.getMessage().contains("UPI_SERVER_PRIVATE_KEY"));
        assertThrows(IllegalStateException.class, () -> KeyRing.load(true, "k1", null, null));
    }

    @Test
    void dev_without_a_key_generates_an_ephemeral_one() {
        KeyRing r = KeyRing.load(false, "k1", null, null);
        assertEquals("k1", r.currentKeyId());
        assertNotNull(r.currentPublicKey());
    }

    @Test
    void configured_key_is_loaded_and_public_key_derived_from_it() {
        KeyPair kp = KeyRing.generateRsa(2048);
        KeyRing r = KeyRing.load(true, "prod-1", KeyRing.encodePrivate(kp.getPrivate()), null);
        assertEquals(kp.getPublic(), r.currentPublicKey());
        assertEquals(16, r.currentPublicKeyFingerprint().length());
    }

    @Test
    void invalid_key_error_does_not_echo_the_secret() {
        String secret = "TOP-SECRET-NOT-A-KEY-AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> KeyRing.load(true, "k1", secret, null));
        assertFalse(e.getMessage().contains(secret));
        assertNull(e.getCause());
    }

    @Test
    void weak_keys_are_rejected() {
        KeyPair weak = KeyRing.generateRsa(1024);
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> KeyRing.load(false, "k1", KeyRing.encodePrivate(weak.getPrivate()), null));
        assertTrue(e.getMessage().contains("2048"));
    }

    @Test
    void bad_key_ids_and_malformed_retired_specs_are_rejected() {
        assertThrows(IllegalStateException.class, () -> KeyRing.load(false, "bad id!", null, null));
        assertThrows(IllegalStateException.class, () -> KeyRing.load(false, "k1", null, "nocolon"));
        KeyPair kp = KeyRing.generateRsa(2048);
        String dup = "k1:" + KeyRing.encodePrivate(kp.getPrivate());
        assertThrows(IllegalStateException.class, () -> KeyRing.load(false, "k1", null, dup), "duplicate id");
    }

    @Test
    void current_key_is_first_in_the_decrypt_order() {
        KeyPair old = KeyRing.generateRsa(2048);
        KeyRing r = KeyRing.load(false, "k2", null, "k1:" + KeyRing.encodePrivate(old.getPrivate()));
        assertEquals(java.util.List.of("k2", "k1"), r.decryptKeyIds());
    }

    /** Extracts the PKCS#1 RSAPrivateKey that sits inside a PKCS#8 structure (what `openssl genpkey -outform DER` emits on OpenSSL 3.x). */
    private static byte[] pkcs1From(byte[] pkcs8) {
        int[] pos = {0};
        readTlv(pkcs8, pos, true);                       // outer SEQUENCE: step INTO it
        readTlv(pkcs8, pos, false);                      // version INTEGER
        readTlv(pkcs8, pos, false);                      // AlgorithmIdentifier SEQUENCE
        return readTlv(pkcs8, pos, false);               // OCTET STRING content = PKCS#1 key
    }

    private static byte[] readTlv(byte[] b, int[] pos, boolean stepInto) {
        int p = pos[0] + 1;                              // skip tag
        int len = b[p++] & 0xff;
        if (len >= 0x80) { int n = len & 0x7f; len = 0; for (int i = 0; i < n; i++) len = (len << 8) | (b[p++] & 0xff); }
        byte[] content = java.util.Arrays.copyOfRange(b, p, p + len);
        pos[0] = stepInto ? p : p + len;
        return content;
    }

    @Test
    void a_pkcs1_key_is_rejected_with_an_actionable_hint_and_without_echoing_it() {
        byte[] pkcs8 = KeyRing.generateRsa(2048).getPrivate().getEncoded();
        String pkcs1 = java.util.Base64.getEncoder().encodeToString(pkcs1From(pkcs8));
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> KeyRing.load(true, "k1", pkcs1, null));
        assertTrue(e.getMessage().contains("PKCS#8"), e.getMessage());
        assertTrue(e.getMessage().contains("openssl pkcs8 -topk8"), "tells the operator how to fix it");
        assertFalse(e.getMessage().contains(pkcs1.substring(0, 30)));
        // and the proper PKCS#8 form of the same key is accepted
        assertDoesNotThrow(() -> KeyRing.load(true, "k1", java.util.Base64.getEncoder().encodeToString(pkcs8), null));
    }
}
