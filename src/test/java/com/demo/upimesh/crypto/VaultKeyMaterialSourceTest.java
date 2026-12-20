package com.demo.upimesh.crypto;

import com.demo.upimesh.core.PaymentSigner;
import com.demo.upimesh.model.PaymentInstruction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.security.KeyPair;
import java.time.Duration;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** The Vault key source against a fake Vault server: auth flows, failure modes and secret hygiene. */
class VaultKeyMaterialSourceTest {

    private FakeVault vault;
    private String privateKeyB64;

    @BeforeEach
    void start() throws Exception {
        vault = new FakeVault();
        KeyPair kp = KeyRing.generateRsa(2048);
        privateKeyB64 = KeyRing.encodePrivate(kp.getPrivate());
        vault.currentPrivateKey = privateKeyB64;
    }

    @AfterEach void stop() { vault.close(); }

    private VaultKeyMaterialSource.Config cfg(String token, String roleId, String secretId) {
        return new VaultKeyMaterialSource.Config(vault.address(), FakeVault.KEY_PATH, token, roleId, secretId,
                "", Duration.ofSeconds(2), false);
    }

    /** No exception text, however nested, may contain a credential or key material. */
    private void assertNoSecrets(Throwable t, String... secrets) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            String msg = String.valueOf(c.getMessage());
            for (String s : secrets) assertFalse(msg.contains(s), "leaked '" + s.substring(0, Math.min(8, s.length())) + "...' in: " + msg);
        }
    }

    // ------------------------------------------------------------------ happy paths

    @Test
    void reads_the_key_material_with_a_token_and_it_is_usable_for_encryption() {
        vault.validTokens.add("s.static-token");
        KeyMaterial m = new VaultKeyMaterialSource(cfg("s.static-token", "", "")).load();
        assertEquals("k1", m.currentKeyId());
        assertEquals(privateKeyB64, m.currentPrivateKeyBase64());

        KeyRing ring = KeyRing.load(true, m.currentKeyId(), m.currentPrivateKeyBase64(), m.retiredKeysSpec());
        HybridCryptoService crypto = new HybridCryptoService(ring);
        PaymentInstruction p = new PaymentInstruction("alice@demo", "bob@demo", new BigDecimal("1.00"), null,
                UUID.randomUUID().toString(), System.currentTimeMillis());
        p.setSignature(PaymentSigner.sign(p, PaymentSigner.generateKeyPair().getPrivate()));
        assertEquals("alice@demo", crypto.decrypt(crypto.encrypt(p), "k1").getSenderVpa());
    }

    @Test
    void approle_login_happens_once_and_the_client_token_is_reused() {
        VaultKeyMaterialSource src = new VaultKeyMaterialSource(cfg("", "role-1", "secret-id-very-secret"));
        src.load();
        src.load();
        assertEquals(1, vault.logins.get());
        assertEquals(2, vault.reads.get());
        assertEquals(vault.tokensSeen.get(0), vault.tokensSeen.get(1));
    }

    @Test
    void an_expired_client_token_triggers_one_transparent_re_login() {
        VaultKeyMaterialSource src = new VaultKeyMaterialSource(cfg("", "role-1", "secret-id-very-secret"));
        src.load();
        vault.expireAllTokens();                 // Vault revoked/expired the short-lived token
        KeyMaterial again = src.load();
        assertEquals("k1", again.currentKeyId());
        assertEquals(2, vault.logins.get());
    }

    @Test
    void the_namespace_header_is_sent_when_configured() {
        vault.validTokens.add("s.t");
        new VaultKeyMaterialSource(new VaultKeyMaterialSource.Config(vault.address(), FakeVault.KEY_PATH, "s.t", "", "",
                "team-a", Duration.ofSeconds(2), false)).load();
        assertTrue(vault.namespacesSeen.contains("team-a"));
    }

    @Test
    void retired_keys_are_passed_through() {
        vault.validTokens.add("s.t");
        vault.retiredKeys = "k0:" + privateKeyB64;
        assertEquals("k0:" + privateKeyB64, new VaultKeyMaterialSource(cfg("s.t", "", "")).load().retiredKeysSpec());
    }

    // ------------------------------------------------------------------ failures

    @Test
    void a_rejected_static_token_fails_without_leaking_it() {
        KeyManagementException e = assertThrows(KeyManagementException.class,
                () -> new VaultKeyMaterialSource(cfg("s.stolen-or-expired-token", "", "")).load());
        assertNoSecrets(e, "s.stolen-or-expired-token", privateKeyB64);
    }

    @Test
    void wrong_approle_credentials_fail_without_leaking_the_secret_id() {
        KeyManagementException e = assertThrows(KeyManagementException.class,
                () -> new VaultKeyMaterialSource(cfg("", "role-1", "WRONG-secret-id-value")).load());
        assertTrue(e.getMessage().contains("login failed"));
        assertNoSecrets(e, "WRONG-secret-id-value", "secret-id-very-secret");
    }

    @Test
    void missing_path_server_errors_and_malformed_responses_fail_cleanly() {
        vault.validTokens.add("s.t");
        vault.forcedStatus = 500;
        assertThrows(KeyManagementException.class, () -> new VaultKeyMaterialSource(cfg("s.t", "", "")).load());
        vault.forcedStatus = 404;
        assertTrue(assertThrows(KeyManagementException.class,
                () -> new VaultKeyMaterialSource(cfg("s.t", "", "")).load()).getMessage().contains("not found"));
        vault.forcedStatus = 0;
        vault.forcedBody = "this is not json {";
        assertThrows(KeyManagementException.class, () -> new VaultKeyMaterialSource(cfg("s.t", "", "")).load());
        vault.forcedBody = "{\"data\":{\"data\":{\"current_key_id\":\"k1\"}}}";   // no private key
        assertTrue(assertThrows(KeyManagementException.class,
                () -> new VaultKeyMaterialSource(cfg("s.t", "", "")).load()).getMessage().contains("lacks"));
    }

    @Test
    void a_hung_vault_cannot_hang_the_application() {
        vault.validTokens.add("s.t");
        vault.delayMs = 1500;
        VaultKeyMaterialSource src = new VaultKeyMaterialSource(new VaultKeyMaterialSource.Config(vault.address(),
                FakeVault.KEY_PATH, "s.t", "", "", "", Duration.ofMillis(300), false));
        long t0 = System.nanoTime();
        assertThrows(KeyManagementException.class, src::load);
        assertTrue(Duration.ofNanos(System.nanoTime() - t0).toMillis() < 1400, "the request timed out instead of waiting");
    }

    @Test
    void unreachable_vault_fails_with_a_generic_message() throws Exception {
        String address = vault.address();
        vault.close();
        KeyManagementException e = assertThrows(KeyManagementException.class, () -> new VaultKeyMaterialSource(
                new VaultKeyMaterialSource.Config(address, FakeVault.KEY_PATH, "s.t", "", "", "", Duration.ofMillis(500), false)).load());
        assertNoSecrets(e, "s.t");
        vault = new FakeVault();   // so tearDown has something to close
    }

    @Test
    void redirects_are_never_followed_so_the_token_cannot_be_forwarded_elsewhere() throws Exception {
        try (FakeVault attacker = new FakeVault()) {
            attacker.validTokens.add("s.t");
            vault.validTokens.add("s.t");
            vault.redirectTo = attacker.address() + "/v1/" + FakeVault.KEY_PATH;
            assertThrows(KeyManagementException.class, () -> new VaultKeyMaterialSource(cfg("s.t", "", "")).load());
            assertEquals(0, attacker.reads.get(), "the token never reached the redirect target");
        }
    }

    // ------------------------------------------------------------------ configuration validation

    @Test
    void production_requires_https() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> new VaultKeyMaterialSource(
                new VaultKeyMaterialSource.Config("http://vault.internal:8200", FakeVault.KEY_PATH, "s.t", "", "", "", Duration.ofSeconds(1), true)));
        assertTrue(e.getMessage().contains("https"));
        assertDoesNotThrow(() -> new VaultKeyMaterialSource(new VaultKeyMaterialSource.Config(
                "https://vault.internal:8200", FakeVault.KEY_PATH, "s.t", "", "", "", Duration.ofSeconds(1), true)));
    }

    @Test
    void missing_address_credentials_or_unsafe_paths_are_rejected_at_startup() {
        assertThrows(IllegalStateException.class, () -> new VaultKeyMaterialSource(new VaultKeyMaterialSource.Config(
                "", FakeVault.KEY_PATH, "s.t", "", "", "", Duration.ofSeconds(1), false)));
        assertThrows(IllegalStateException.class, () -> new VaultKeyMaterialSource(cfg("", "", "")));
        assertThrows(IllegalStateException.class, () -> new VaultKeyMaterialSource(cfg("", "role-only", "")));
        for (String bad : new String[]{"../sys/seal", "secret/data/a b", "secret/data/x?y=1", "", "secret//data/../x%2e"}) {
            assertThrows(IllegalStateException.class, () -> new VaultKeyMaterialSource(new VaultKeyMaterialSource.Config(
                    vault.address(), bad, "s.t", "", "", "", Duration.ofSeconds(1), false)), bad);
        }
    }

    @Test
    void key_material_never_prints_its_secrets() {
        KeyMaterial m = new KeyMaterial("k1", privateKeyB64, "k0:" + privateKeyB64);
        assertFalse(m.toString().contains(privateKeyB64.substring(0, 20)));
        assertTrue(m.toString().contains("k1"));
    }
}
