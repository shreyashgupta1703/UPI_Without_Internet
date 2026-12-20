package com.demo.upimesh.crypto;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.regex.Pattern;

/**
 * Reads the server key material from HashiCorp Vault (KV secrets engine v2) using only the JDK HTTP client.
 *
 * Expected secret at `path` (e.g. secret/data/upi-mesh/server-keys), fields:
 *   current_key_id, current_private_key (base64 PKCS#8), retired_keys (optional, "kid:base64,kid2:base64")
 *
 * Authentication: a Vault token (VAULT_TOKEN) or AppRole (VAULT_ROLE_ID + VAULT_SECRET_ID). AppRole is preferred in
 * production because the client token is short-lived and is re-obtained automatically when it expires.
 *
 * Safety properties (all tested):
 *  - production requires https:// (the token and the key cross the network);
 *  - redirects are never followed (a redirect could forward the token to another host);
 *  - every request has a timeout, so a hung Vault cannot hang the application;
 *  - the Vault path is restricted to a safe character set (no URL manipulation);
 *  - exceptions and logs never contain the token, secret id, response body or key material.
 */
public final class VaultKeyMaterialSource implements KeyMaterialSource {

    public record Config(String address, String path, String token, String roleId, String secretId,
                         String namespace, Duration timeout, boolean requireTls) {}

    private static final Pattern SAFE_PATH = Pattern.compile("^[A-Za-z0-9/_-]{1,200}$");

    private final Config cfg;
    private final HttpClient http;
    private final ObjectMapper json = new ObjectMapper();
    private volatile String clientToken;

    public VaultKeyMaterialSource(Config cfg) {
        if (cfg.address() == null || cfg.address().isBlank()) {
            throw new IllegalStateException("VAULT_ADDR is required when the key provider is 'vault'");
        }
        if (cfg.requireTls() && !cfg.address().startsWith("https://")) {
            throw new IllegalStateException("VAULT_ADDR must use https:// in production");
        }
        if (cfg.path() == null || !SAFE_PATH.matcher(cfg.path()).matches()) {
            throw new IllegalStateException("The Vault key path is missing or contains illegal characters");
        }
        boolean hasToken = cfg.token() != null && !cfg.token().isBlank();
        boolean hasAppRole = cfg.roleId() != null && !cfg.roleId().isBlank()
                && cfg.secretId() != null && !cfg.secretId().isBlank();
        if (!hasToken && !hasAppRole) {
            throw new IllegalStateException("Vault credentials missing: set VAULT_TOKEN, or VAULT_ROLE_ID and VAULT_SECRET_ID");
        }
        this.cfg = cfg;
        this.clientToken = hasToken ? cfg.token() : null;
        this.http = HttpClient.newBuilder()
                .connectTimeout(cfg.timeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Override
    public String name() {
        return "vault";
    }

    @Override
    public KeyMaterial load() {
        if (clientToken == null) clientToken = loginWithAppRole();
        try {
            return parse(read(clientToken));
        } catch (VaultAuthRejected e) {
            if (!canUseAppRole()) throw new KeyManagementException("Vault rejected the configured token");
            clientToken = loginWithAppRole();              // the short-lived token expired: log in once more
            try {
                return parse(read(clientToken));
            } catch (VaultAuthRejected again) {
                throw new KeyManagementException("Vault denied access to the key path");
            }
        }
    }

    // --------------------------------------------------------------------- HTTP

    private static final class VaultAuthRejected extends RuntimeException {
        VaultAuthRejected() { super(null, null, false, false); }
    }

    private boolean canUseAppRole() {
        return cfg.roleId() != null && !cfg.roleId().isBlank() && cfg.secretId() != null && !cfg.secretId().isBlank();
    }

    private String loginWithAppRole() {
        try {
            String body = json.createObjectNode().put("role_id", cfg.roleId()).put("secret_id", cfg.secretId()).toString();
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base() + "/v1/auth/approle/login"))
                    .timeout(cfg.timeout()).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            namespace(b);
            HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) throw new KeyManagementException("Vault AppRole login failed (HTTP " + r.statusCode() + ")");
            String token = json.readTree(r.body()).path("auth").path("client_token").asText("");
            if (token.isBlank()) throw new KeyManagementException("Vault AppRole login returned no token");
            return token;
        } catch (KeyManagementException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new KeyManagementException("Vault login interrupted");
        } catch (IOException | RuntimeException e) {
            throw new KeyManagementException("Vault login failed (" + e.getClass().getSimpleName() + ")");
        }
    }

    private String read(String token) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base() + "/v1/" + cfg.path()))
                    .timeout(cfg.timeout()).header("X-Vault-Token", token).GET();
            namespace(b);
            HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            switch (r.statusCode()) {
                case 200: return r.body();
                case 401: case 403: throw new VaultAuthRejected();
                case 404: throw new KeyManagementException("Vault key path not found");
                default: throw new KeyManagementException("Vault returned HTTP " + r.statusCode());
            }
        } catch (KeyManagementException | VaultAuthRejected e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new KeyManagementException("Vault request interrupted");
        } catch (IOException | RuntimeException e) {
            throw new KeyManagementException("Vault request failed (" + e.getClass().getSimpleName() + ")");
        }
    }

    private KeyMaterial parse(String body) {
        try {
            JsonNode root = json.readTree(body).path("data");
            JsonNode data = root.path("data").isObject() ? root.path("data") : root;   // KV v2, else v1
            String id = data.path("current_key_id").asText("");
            String key = data.path("current_private_key").asText("");
            if (id.isBlank() || key.isBlank()) {
                throw new KeyManagementException("The Vault secret lacks current_key_id or current_private_key");
            }
            return new KeyMaterial(id, key, data.path("retired_keys").asText(""));
        } catch (KeyManagementException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw new KeyManagementException("The Vault response could not be parsed");
        }
    }

    private String base() {
        return cfg.address().endsWith("/") ? cfg.address().substring(0, cfg.address().length() - 1) : cfg.address();
    }

    private void namespace(HttpRequest.Builder b) {
        if (cfg.namespace() != null && !cfg.namespace().isBlank()) b.header("X-Vault-Namespace", cfg.namespace());
    }
}
