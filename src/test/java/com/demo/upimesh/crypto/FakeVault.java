package com.demo.upimesh.crypto;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** A tiny in-process HashiCorp-Vault look-alike (KV v2 + AppRole) for tests. */
final class FakeVault implements AutoCloseable {

    static final String KEY_PATH = "secret/data/upi-mesh/server-keys";

    final HttpServer server;
    final Set<String> validTokens = ConcurrentHashMap.newKeySet();
    final AtomicInteger logins = new AtomicInteger();
    final AtomicInteger reads = new AtomicInteger();
    final List<String> tokensSeen = new CopyOnWriteArrayList<>();
    final List<String> namespacesSeen = new CopyOnWriteArrayList<>();

    volatile String roleId = "role-1";
    volatile String secretId = "secret-id-very-secret";
    volatile String currentKeyId = "k1";
    volatile String currentPrivateKey = "";
    volatile String retiredKeys = "";
    volatile int forcedStatus = 0;          // when != 0, every secret read returns this status
    volatile String forcedBody = null;      // when != null, the 200 body is replaced by this
    volatile long delayMs = 0;
    volatile String redirectTo = null;

    FakeVault() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/auth/approle/login", this::login);
        server.createContext("/v1/" + KEY_PATH, this::read);
        server.start();
    }

    String address() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

    private void login(HttpExchange ex) throws IOException {
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        namespacesSeen.add(String.valueOf(ex.getRequestHeaders().getFirst("X-Vault-Namespace")));
        if (!body.contains("\"" + roleId + "\"") || !body.contains("\"" + secretId + "\"")) {
            respond(ex, 400, "{\"errors\":[\"invalid role or secret ID\"]}");
            return;
        }
        String token = "s.client-token-" + logins.incrementAndGet();
        validTokens.add(token);
        respond(ex, 200, "{\"auth\":{\"client_token\":\"" + token + "\",\"lease_duration\":3600}}");
    }

    private void read(HttpExchange ex) throws IOException {
        reads.incrementAndGet();
        if (delayMs > 0) {
            try { Thread.sleep(delayMs); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        String token = ex.getRequestHeaders().getFirst("X-Vault-Token");
        tokensSeen.add(String.valueOf(token));
        namespacesSeen.add(String.valueOf(ex.getRequestHeaders().getFirst("X-Vault-Namespace")));
        if (redirectTo != null) {
            ex.getResponseHeaders().add("Location", redirectTo);
            respond(ex, 302, "");
            return;
        }
        if (forcedStatus != 0) { respond(ex, forcedStatus, "{\"errors\":[\"boom\"]}"); return; }
        if (token == null || !validTokens.contains(token)) { respond(ex, 403, "{\"errors\":[\"permission denied\"]}"); return; }
        if (forcedBody != null) { respond(ex, 200, forcedBody); return; }
        respond(ex, 200, "{\"data\":{\"data\":{\"current_key_id\":\"" + currentKeyId + "\",\"current_private_key\":\""
                + currentPrivateKey + "\",\"retired_keys\":\"" + retiredKeys + "\"},\"metadata\":{\"version\":3}}}");
    }

    private static void respond(HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length == 0 ? -1 : b.length);
        if (b.length > 0) ex.getResponseBody().write(b);
        ex.close();
    }

    void expireAllTokens() { validTokens.clear(); }

    @Override public void close() { server.stop(0); }
}
