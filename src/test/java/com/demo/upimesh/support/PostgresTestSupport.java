package com.demo.upimesh.support;

import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Where PostgreSQL-backed tests get their database, in priority order:
 *  1. UPI_TEST_PG_URL (+ UPI_TEST_PG_USER / UPI_TEST_PG_PASSWORD): an existing server, e.g. a CI service
 *     container or a local install;
 *  2. a throw-away Testcontainers PostgreSQL 16 container, if Docker is available;
 *  3. otherwise the PostgreSQL tests are SKIPPED (never failed), so ./mvnw test still works without Docker.
 */
public final class PostgresTestSupport {

    public record Target(String jdbcUrl, String user, String password) {}

    private static PostgreSQLContainer<?> container;
    private static Target target;
    private static boolean resolved;

    private PostgresTestSupport() {}

    public static synchronized Target target() {
        if (resolved) return target;
        resolved = true;
        String url = System.getenv("UPI_TEST_PG_URL");
        if (url != null && !url.isBlank()) {
            target = new Target(url,
                    System.getenv().getOrDefault("UPI_TEST_PG_USER", "postgres"),
                    System.getenv().getOrDefault("UPI_TEST_PG_PASSWORD", ""));
            return target;
        }
        try {
            if (DockerClientFactory.instance().isDockerAvailable()) {
                container = new PostgreSQLContainer<>("postgres:16-alpine");
                container.start(); // stopped by Testcontainers' Ryuk sidecar when the JVM exits
                target = new Target(container.getJdbcUrl(), container.getUsername(), container.getPassword());
            }
        } catch (RuntimeException e) {
            target = null; // Docker present but unusable: skip rather than fail
        }
        return target;
    }

    /** Used by @EnabledIf on the PostgreSQL test classes. */
    public static boolean isAvailable() {
        return target() != null;
    }
}
