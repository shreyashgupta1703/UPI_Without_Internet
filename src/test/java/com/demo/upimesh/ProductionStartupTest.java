package com.demo.upimesh;

import com.demo.upimesh.crypto.KeyRing;
import com.demo.upimesh.model.AccountRepository;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;

import static org.junit.jupiter.api.Assertions.*;

/** Fail-safe startup: production refuses to run with missing secrets or demo features on. */
class ProductionStartupTest {

    private static String rootMessage(Throwable t) {
        StringBuilder all = new StringBuilder();
        for (Throwable c = t; c != null; c = c.getCause()) all.append(c.getMessage()).append(" | ");
        return all.toString();
    }

    @Test
    void prod_without_secrets_does_not_start() {
        Exception e = assertThrows(Exception.class, () -> SpringApplication.run(UpiMeshApplication.class,
                "--server.port=0", "--spring.main.banner-mode=off",
                "--spring.datasource.url=jdbc:h2:mem:prod_fail;DB_CLOSE_DELAY=-1",
                "--upi.security.environment=prod"));
        String msg = rootMessage(e);
        assertTrue(msg.contains("UPI_SERVER_PRIVATE_KEY") || msg.contains("UPI_ADMIN_TOKEN"), msg);
    }

    @Test
    void prod_with_demo_enabled_does_not_start() {
        String key = KeyRing.encodePrivate(KeyRing.generateRsa(2048).getPrivate());
        Exception e = assertThrows(Exception.class, () -> SpringApplication.run(UpiMeshApplication.class,
                "--server.port=0", "--spring.main.banner-mode=off",
                "--spring.datasource.url=jdbc:h2:mem:prod_demo;DB_CLOSE_DELAY=-1",
                "--upi.security.environment=prod", "--upi.crypto.private-key=" + key,
                "--upi.security.admin-token=" + "a".repeat(40), "--upi.demo.enabled=true"));
        assertTrue(rootMessage(e).contains("UPI_DEMO_ENABLED"));
        assertFalse(rootMessage(e).contains(key), "the key must never appear in an error message");
    }

    @Test
    void a_fully_configured_prod_starts_without_demo_data() {
        String key = KeyRing.encodePrivate(KeyRing.generateRsa(2048).getPrivate());
        try (ConfigurableApplicationContext ctx = SpringApplication.run(UpiMeshApplication.class,
                "--server.port=0", "--spring.main.banner-mode=off",
                "--spring.datasource.url=jdbc:h2:mem:prod_ok;DB_CLOSE_DELAY=-1",
                "--upi.security.environment=prod", "--upi.crypto.private-key=" + key,
                "--upi.security.admin-token=" + "a".repeat(40), "--upi.demo.enabled=false")) {
            assertEquals(0, ctx.getBean(AccountRepository.class).count(), "no demo accounts in prod");
        }
    }
}
