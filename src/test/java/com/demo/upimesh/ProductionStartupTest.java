package com.demo.upimesh;

import com.demo.upimesh.crypto.KeyRing;
import com.demo.upimesh.model.AccountRepository;
import com.demo.upimesh.support.PostgresTestSupport;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Fail-safe startup: production refuses to run with missing secrets, demo features, or an H2 database. */
class ProductionStartupTest {

    private static String rootMessage(Throwable t) {
        StringBuilder all = new StringBuilder();
        for (Throwable c = t; c != null; c = c.getCause()) all.append(c.getMessage()).append(" | ");
        return all.toString();
    }

    @Test
    void prod_without_secrets_does_not_start() {
        Exception e = assertThrows(Exception.class, () -> SpringApplication.run(UpiMeshApplication.class,
                "--server.port=0", "--management.server.port=0", "--spring.main.banner-mode=off", "--spring.profiles.active=dev",
                "--spring.datasource.url=jdbc:h2:mem:prod_fail;DB_CLOSE_DELAY=-1",
                "--upi.security.environment=prod"));
        String msg = rootMessage(e);
        assertTrue(msg.contains("UPI_SERVER_PRIVATE_KEY") || msg.contains("UPI_ADMIN_TOKEN"), msg);
    }

    @Test
    void prod_with_demo_enabled_does_not_start() {
        String key = KeyRing.encodePrivate(KeyRing.generateRsa(2048).getPrivate());
        Exception e = assertThrows(Exception.class, () -> SpringApplication.run(UpiMeshApplication.class,
                "--server.port=0", "--management.server.port=0", "--spring.main.banner-mode=off", "--spring.profiles.active=dev",
                "--spring.datasource.url=jdbc:h2:mem:prod_demo;DB_CLOSE_DELAY=-1",
                "--upi.security.environment=prod", "--upi.crypto.private-key=" + key,
                "--upi.security.admin-token=" + "a".repeat(40), "--upi.demo.enabled=true"));
        assertTrue(rootMessage(e).contains("UPI_DEMO_ENABLED"));
        assertFalse(rootMessage(e).contains(key), "the key must never appear in an error message");
    }

    @Test
    void prod_with_an_h2_database_does_not_start() {
        String key = KeyRing.encodePrivate(KeyRing.generateRsa(2048).getPrivate());
        Exception e = assertThrows(Exception.class, () -> SpringApplication.run(UpiMeshApplication.class,
                "--server.port=0", "--management.server.port=0", "--spring.main.banner-mode=off", "--spring.profiles.active=dev",
                "--spring.datasource.url=jdbc:h2:mem:prod_h2;DB_CLOSE_DELAY=-1",
                "--upi.security.environment=prod", "--upi.crypto.private-key=" + key,
                "--upi.security.admin-token=" + "a".repeat(40), "--upi.demo.enabled=false"));
        assertTrue(rootMessage(e).contains("PostgreSQL"), rootMessage(e));
    }

    @Test
    void the_prod_profile_without_database_credentials_does_not_start() {
        Exception e = assertThrows(Exception.class, () -> SpringApplication.run(UpiMeshApplication.class,
                "--server.port=0", "--management.server.port=0", "--spring.main.banner-mode=off", "--spring.profiles.active=prod",
                // everything else prod needs is supplied, so the database settings are the ONLY thing missing
                "--UPI_REDIS_HOST=localhost", "--UPI_REDIS_PASSWORD=unused", "--UPI_KAFKA_BOOTSTRAP_SERVERS=localhost:9092"));
        assertTrue(rootMessage(e).contains("UPI_DB_URL"), "a missing DB variable must fail startup: " + rootMessage(e));
    }

    @Test
    void a_fully_configured_prod_starts_on_postgresql_without_demo_data() throws Exception {
        PostgresTestSupport.Target pg = PostgresTestSupport.target();
        assumeTrue(pg != null, "needs PostgreSQL (UPI_TEST_PG_URL or Docker)");
        String schema = "prod_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection c = DriverManager.getConnection(pg.jdbcUrl(), pg.user(), pg.password());
             Statement s = c.createStatement()) {
            s.execute("CREATE SCHEMA " + schema);
        }
        String sep = pg.jdbcUrl().contains("?") ? "&" : "?";
        String key = KeyRing.encodePrivate(KeyRing.generateRsa(2048).getPrivate());
        try (ConfigurableApplicationContext ctx = SpringApplication.run(UpiMeshApplication.class,
                "--server.port=0", "--management.server.port=0", "--spring.main.banner-mode=off", "--spring.profiles.active=prod",
                "--UPI_DB_URL=" + pg.jdbcUrl() + sep + "currentSchema=" + schema,
                "--UPI_DB_USER=" + pg.user(), "--UPI_DB_PASSWORD=" + pg.password(),
                "--UPI_REDIS_HOST=localhost", "--UPI_REDIS_PASSWORD=unused", "--UPI_KAFKA_BOOTSTRAP_SERVERS=localhost:9092",
                "--upi.crypto.provider=env", "--upi.crypto.private-key=" + key,
                "--upi.security.admin-token=" + "a".repeat(40))) {
            assertEquals(0, ctx.getBean(AccountRepository.class).count(), "no demo accounts in prod");
        }
    }
}
