package com.demo.upimesh;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.*;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** Guards against committing credentials: scans the repository sources and config. */
class SecretHygieneTest {

    private static final Pattern PEM = Pattern.compile("-----BEGIN [A-Z ]*PRIVATE KEY-----");
    // base64 PKCS#8 / DER private keys start with MII... and are hundreds of chars long
    private static final Pattern DER_BLOB = Pattern.compile("MII[A-Za-z0-9+/]{200,}");
    private static final Pattern AWS_KEY = Pattern.compile("AKIA[0-9A-Z]{16}");

    @Test
    void no_private_keys_or_tokens_in_sources_or_config() throws IOException {
        Path root = Paths.get("").toAbsolutePath();
        try (Stream<Path> files = Files.walk(root)) {
            List<Path> candidates = files
                    .filter(Files::isRegularFile)
                    .filter(p -> !p.toString().contains("/target/") && !p.toString().contains("/.git/"))
                    .filter(p -> p.toString().matches(".*\\.(java|properties|yml|yaml|xml|md|sql|html|env|example|txt)$")
                            || p.getFileName().toString().startsWith(".env"))
                    .filter(p -> !p.getFileName().toString().equals("SecretHygieneTest.java"))
                    .toList();
            for (Path p : candidates) {
                String content = Files.readString(p);
                assertFalse(PEM.matcher(content).find(), "PEM private key in " + p);
                assertFalse(DER_BLOB.matcher(content).find(), "base64 key blob in " + p);
                assertFalse(AWS_KEY.matcher(content).find(), "cloud access key in " + p);
            }
        }
    }

    @Test
    void gitignore_protects_env_and_key_files() throws IOException {
        String gi = Files.readString(Paths.get(".gitignore"));
        assertTrue(gi.contains(".env"));
        assertTrue(gi.contains("*.pem"));
        assertTrue(gi.contains("*.key"));
    }

    @Test
    void env_example_has_no_real_values_for_secrets() throws IOException {
        for (String line : Files.readAllLines(Paths.get(".env.example"))) {
            if (line.startsWith("UPI_ADMIN_TOKEN=") || line.startsWith("UPI_SERVER_PRIVATE_KEY=")
                    || line.startsWith("UPI_RETIRED_PRIVATE_KEYS=") || line.startsWith("UPI_DB_PASSWORD=")
                    || line.startsWith("POSTGRES_PASSWORD=") || line.startsWith("REDIS_PASSWORD=")) {
                assertEquals(line.indexOf('=') + 1, line.length(), "secret placeholder must be empty: " + line.split("=")[0]);
            }
        }
    }
}
