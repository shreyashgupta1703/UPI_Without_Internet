package com.demo.upimesh.support;

import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;

/**
 * Where Redis-backed tests get a Redis, in priority order: UPI_TEST_REDIS_HOST/PORT/PASSWORD (an existing
 * server, e.g. a CI service container); a throw-away Testcontainers Redis 7 if Docker is available;
 * otherwise the Redis tests are SKIPPED.
 */
public final class RedisTestSupport {

    public record Target(String host, int port, String password) {}

    private static GenericContainer<?> container;
    private static Target target;
    private static boolean resolved;

    private RedisTestSupport() {}

    public static synchronized Target target() {
        if (resolved) return target;
        resolved = true;
        String host = System.getenv("UPI_TEST_REDIS_HOST");
        if (host != null && !host.isBlank()) {
            target = new Target(host, Integer.parseInt(System.getenv().getOrDefault("UPI_TEST_REDIS_PORT", "6379")),
                    System.getenv().getOrDefault("UPI_TEST_REDIS_PASSWORD", ""));
            return target;
        }
        try {
            if (DockerClientFactory.instance().isDockerAvailable()) {
                container = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
                container.start();
                target = new Target(container.getHost(), container.getMappedPort(6379), "");
            }
        } catch (RuntimeException e) {
            target = null;
        }
        return target;
    }

    public static boolean isAvailable() {
        return target() != null;
    }
}
