package com.demo.upimesh.config;

import java.util.ArrayList;
import java.util.List;

/**
 * Startup validation of security-relevant configuration. Pure logic (no Spring)
 * so it is unit-testable. Error messages list only the NAMES of problematic
 * variables - never their values.
 */
public record SecuritySettings(String environment, String adminToken,
                               String serverPrivateKey, boolean demoEnabled, String databaseUrl,
                               String keyProvider) {

    /** Backwards-compatible constructors (older call sites and tests). */
    public SecuritySettings(String environment, String adminToken, String serverPrivateKey, boolean demoEnabled, String databaseUrl) {
        this(environment, adminToken, serverPrivateKey, demoEnabled, databaseUrl, "env");
    }

    public SecuritySettings(String environment, String adminToken, String serverPrivateKey, boolean demoEnabled) {
        this(environment, adminToken, serverPrivateKey, demoEnabled, "", "env");
    }

    public boolean usesVault() {
        return "vault".equalsIgnoreCase(keyProvider);
    }

    public boolean isProduction() {
        return "prod".equalsIgnoreCase(environment);
    }

    public boolean hasAdminToken() {
        return adminToken != null && !adminToken.isBlank();
    }

    public void validate() {
        List<String> problems = new ArrayList<>();
        if (!"dev".equalsIgnoreCase(environment) && !"prod".equalsIgnoreCase(environment)) {
            problems.add("UPI_ENV must be 'dev' or 'prod'");
        }
        if (keyProvider != null && !keyProvider.isBlank()
                && !"env".equalsIgnoreCase(keyProvider) && !"vault".equalsIgnoreCase(keyProvider)) {
            problems.add("upi.crypto.provider must be 'env' or 'vault'");
        }
        if (hasAdminToken() && adminToken.length() < 16) {
            problems.add("UPI_ADMIN_TOKEN must be at least 16 characters");
        }
        if (isProduction()) {
            if (!usesVault() && (serverPrivateKey == null || serverPrivateKey.isBlank())) {
                problems.add("UPI_SERVER_PRIVATE_KEY is required in production (or use the vault key provider)");
            }
            if (!hasAdminToken() || adminToken.length() < 32) {
                problems.add("UPI_ADMIN_TOKEN (>= 32 characters) is required in production");
            }
            if (demoEnabled) {
                problems.add("UPI_DEMO_ENABLED must be false in production");
            }
            if (databaseUrl != null && databaseUrl.toLowerCase().startsWith("jdbc:h2:")) {
                problems.add("UPI_DB_URL must point to PostgreSQL in production (H2 is a development database)");
            }
        }
        if (!problems.isEmpty()) {
            throw new IllegalStateException("Insecure or incomplete configuration: " + String.join("; ", problems));
        }
    }
}
