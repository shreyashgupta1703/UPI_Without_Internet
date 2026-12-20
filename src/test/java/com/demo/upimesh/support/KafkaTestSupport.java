package com.demo.upimesh.support;

import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Kafka for end-to-end tests: UPI_TEST_KAFKA_BOOTSTRAP (an existing broker) or a throw-away Testcontainers
 * Kafka if Docker is available; otherwise the Kafka tests are SKIPPED.
 */
public final class KafkaTestSupport {

    private static KafkaContainer container;
    private static String bootstrap;
    private static boolean resolved;

    private KafkaTestSupport() {}

    public static synchronized String bootstrapServers() {
        if (resolved) return bootstrap;
        resolved = true;
        String env = System.getenv("UPI_TEST_KAFKA_BOOTSTRAP");
        if (env != null && !env.isBlank()) {
            bootstrap = env;
            return bootstrap;
        }
        try {
            if (DockerClientFactory.instance().isDockerAvailable()) {
                container = new KafkaContainer(DockerImageName.parse("confluentinc/cp-kafka:7.4.0"));
                container.start();
                bootstrap = container.getBootstrapServers();
            }
        } catch (RuntimeException e) {
            bootstrap = null;
        }
        return bootstrap;
    }

    public static boolean isAvailable() {
        return bootstrapServers() != null;
    }
}
