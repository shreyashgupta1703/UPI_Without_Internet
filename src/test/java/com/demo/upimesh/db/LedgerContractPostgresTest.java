package com.demo.upimesh.db;

import com.demo.upimesh.support.PostgresTestSupport;
import org.junit.jupiter.api.condition.EnabledIf;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.UUID;

/**
 * The SAME ledger contract (migrations, constraints, rollback, the 800+800 race, deadlock freedom,
 * concurrent duplicates) on a real PostgreSQL server. Each test runs in its own schema.
 * Skipped when no PostgreSQL is reachable (see PostgresTestSupport).
 */
@EnabledIf("com.demo.upimesh.support.PostgresTestSupport#isAvailable")
class LedgerContractPostgresTest extends AbstractLedgerContract {

    private String schema;

    @Override protected void prepareIsolatedDatabase() throws Exception {
        schema = "t_" + UUID.randomUUID().toString().replace("-", "");
        PostgresTestSupport.Target t = PostgresTestSupport.target();
        try (Connection c = DriverManager.getConnection(t.jdbcUrl(), t.user(), t.password());
             Statement s = c.createStatement()) {
            s.execute("CREATE SCHEMA " + schema);
        }
    }

    @Override protected Connection newConnection() throws Exception {
        PostgresTestSupport.Target t = PostgresTestSupport.target();
        String sep = t.jdbcUrl().contains("?") ? "&" : "?";
        return DriverManager.getConnection(t.jdbcUrl() + sep + "currentSchema=" + schema, t.user(), t.password());
    }

    @Override protected void dropIsolatedDatabase() throws Exception {
        PostgresTestSupport.Target t = PostgresTestSupport.target();
        try (Connection c = DriverManager.getConnection(t.jdbcUrl(), t.user(), t.password());
             Statement s = c.createStatement()) {
            s.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    @Override protected String fkViolationState() { return "23503"; }
    @Override protected String checkViolationState() { return "23514"; }
}
