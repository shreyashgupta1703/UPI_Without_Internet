package com.demo.upimesh.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SecuritySettingsTest {

    private static final String LONG_TOKEN = "x".repeat(40);

    @Test void dev_defaults_are_allowed() {
        assertDoesNotThrow(() -> new SecuritySettings("dev", "", "", true).validate());
    }

    @Test void prod_requires_key_admin_token_and_disabled_demo() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> new SecuritySettings("prod", "", "", true).validate());
        String m = e.getMessage();
        assertTrue(m.contains("UPI_SERVER_PRIVATE_KEY"));
        assertTrue(m.contains("UPI_ADMIN_TOKEN"));
        assertTrue(m.contains("UPI_DEMO_ENABLED"));
    }

    @Test void a_fully_configured_prod_passes() {
        assertDoesNotThrow(() -> new SecuritySettings("prod", LONG_TOKEN, "somekey", false).validate());
    }

    @Test void short_admin_token_is_rejected_everywhere() {
        assertThrows(IllegalStateException.class, () -> new SecuritySettings("dev", "short", "", true).validate());
        assertThrows(IllegalStateException.class, () -> new SecuritySettings("prod", "x".repeat(20), "k", false).validate());
    }

    @Test void unknown_environment_is_rejected() {
        assertThrows(IllegalStateException.class, () -> new SecuritySettings("staging", "", "", true).validate());
    }

    @Test void error_message_never_contains_secret_values() {
        String secretToken = "abc"; // too short -> triggers an error
        String secretKey = "SUPERSECRETKEYMATERIAL";
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> new SecuritySettings("prod", secretToken, secretKey, true).validate());
        assertFalse(e.getMessage().contains(secretKey));
        assertFalse(e.getMessage().contains("abc"));
    }

    @Test void prod_rejects_an_h2_database() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> new SecuritySettings("prod", LONG_TOKEN, "k", false, "jdbc:h2:mem:x").validate());
        assertTrue(e.getMessage().contains("PostgreSQL"));
        assertDoesNotThrow(() -> new SecuritySettings("prod", LONG_TOKEN, "k", false,
                "jdbc:postgresql://db:5432/upi").validate());
        assertDoesNotThrow(() -> new SecuritySettings("dev", "", "", true, "jdbc:h2:mem:x").validate(), "H2 is fine in dev");
    }

    @Test void database_url_is_never_echoed_in_the_error() {
        String url = "jdbc:h2:mem:secretname";
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> new SecuritySettings("prod", LONG_TOKEN, "k", false, url).validate());
        assertFalse(e.getMessage().contains("secretname"));
    }

    @Test void vault_provider_does_not_need_a_private_key_variable_in_production() {
        assertDoesNotThrow(() -> new SecuritySettings("prod", LONG_TOKEN, "", false, "jdbc:postgresql://db/upi", "vault").validate());
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> new SecuritySettings("prod", LONG_TOKEN, "", false, "jdbc:postgresql://db/upi", "env").validate());
        assertTrue(e.getMessage().contains("UPI_SERVER_PRIVATE_KEY"));
    }

    @Test void unknown_key_provider_is_rejected() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> new SecuritySettings("dev", "", "", true, "", "hsm9000").validate());
        assertTrue(e.getMessage().contains("upi.crypto.provider"));
    }
}
