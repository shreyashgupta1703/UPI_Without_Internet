package com.demo.upimesh.controller;

import com.demo.upimesh.api.ApiError;
import com.demo.upimesh.api.ApiException;
import com.demo.upimesh.api.ErrorCode;
import com.demo.upimesh.core.OpsMetrics;
import com.demo.upimesh.crypto.ServerKeyHolder;
import com.demo.upimesh.model.*;
import com.demo.upimesh.service.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.util.*;

/**
 * REST surface.
 *
 *   PUBLIC  (no admin token)   /api/health, /api/server-key, /api/bridge/ingest, /api/transactions/by-packet/{hash}
 *   ADMIN   (X-Admin-Token)    /api/demo/*, /api/mesh/*, /api/accounts, /api/transactions, /api/audit, /api/metrics
 *
 * Which group an endpoint belongs to is decided in AdminAuthInterceptor (deny by default).
 * All errors are rendered by GlobalExceptionHandler as ApiError.
 */
@RestController
@RequestMapping("/api")
public class ApiController {

    private final ServerKeyHolder serverKey;
    private final DemoService demo;
    private final MeshSimulatorService mesh;
    private final BridgeIngestionService bridge;
    private final AccountRepository accountRepo;
    private final TransactionRepository txRepo;
    private final AuditEventRepository auditRepo;
    private final IdempotencyService idempotency;
    private final OpsMetrics metrics;
    private final DataSource dataSource;

    public ApiController(ServerKeyHolder serverKey, DemoService demo, MeshSimulatorService mesh,
                         BridgeIngestionService bridge, AccountRepository accountRepo,
                         TransactionRepository txRepo, AuditEventRepository auditRepo,
                         IdempotencyService idempotency, OpsMetrics metrics, DataSource dataSource) {
        this.serverKey = serverKey;
        this.demo = demo;
        this.mesh = mesh;
        this.bridge = bridge;
        this.accountRepo = accountRepo;
        this.txRepo = txRepo;
        this.auditRepo = auditRepo;
        this.idempotency = idempotency;
        this.metrics = metrics;
        this.dataSource = dataSource;
    }

    // --------------------------------------------------------------- health

    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> health() {
        boolean dbUp;
        try (Connection c = dataSource.getConnection()) {
            dbUp = c.isValid(2);
        } catch (Exception e) {
            dbUp = false;
        }
        Map<String, Object> body = Map.of(
                "status", dbUp ? "UP" : "DOWN",
                "service", "upi-mesh",
                "checks", Map.of("database", dbUp ? "UP" : "DOWN"));
        return ResponseEntity.status(dbUp ? 200 : 503).body(body);
    }

    @GetMapping("/metrics")
    public Map<String, Long> metrics() {
        return metrics.snapshot();
    }

    // ------------------------------------------------------------------ key

    @GetMapping("/server-key")
    public Map<String, String> getServerPublicKey() {
        return Map.of(
                "publicKey", serverKey.getPublicKeyBase64(),
                "keyId", serverKey.getKeyId(),
                "algorithm", "RSA-2048 / OAEP-SHA256",
                "hybridScheme", "RSA-OAEP encrypts an AES-256-GCM session key; keyId is bound in as GCM AAD",
                "signatureScheme", "Ed25519 over the canonical payment fields, by the sender's registered device key"
        );
    }

    // ---------------------------------------------------------------- demo

    /**
     * Demo helper: build a SIGNED packet on the server (simulating a sender phone)
     * and inject it into the mesh at the given device.
     */
    @PostMapping("/demo/send")
    public ResponseEntity<?> demoSend(@Valid @RequestBody DemoSendRequest req) {
        String startDevice = req.startDevice == null ? "phone-alice" : req.startDevice;
        if (mesh.getDevice(startDevice) == null) {
            throw new ApiException(ErrorCode.NOT_FOUND);
        }
        MeshPacket packet = demo.createPacket(
                req.senderVpa, req.receiverVpa, req.amount, req.pin,
                req.ttl == null ? 5 : req.ttl);
        mesh.inject(startDevice, packet);

        return ResponseEntity.ok(Map.of(
                "packetId", packet.getPacketId(),
                "ciphertextPreview", packet.getCiphertext().substring(0, 64) + "...",
                "ttl", packet.getTtl(),
                "injectedAt", startDevice
        ));
    }

    public static class DemoSendRequest {
        @NotBlank @Size(max = 100) public String senderVpa;
        @NotBlank @Size(max = 100) public String receiverVpa;
        @NotNull @DecimalMin("0.01") public BigDecimal amount;
        @Size(max = 32) public String pin; // ignored by the server; kept for dashboard compatibility
        @Min(0) @Max(32) public Integer ttl;
        @Size(max = 64) public String startDevice;
    }

    // -------------------------------------------------------------- mesh sim

    @GetMapping("/mesh/state")
    public Map<String, Object> meshState() {
        List<Map<String, Object>> deviceData = new ArrayList<>();
        for (VirtualDevice d : mesh.getDevices()) {
            deviceData.add(Map.of(
                    "deviceId", d.getDeviceId(),
                    "hasInternet", d.hasInternet(),
                    "packetCount", d.packetCount(),
                    "packetIds", d.getHeldPackets().stream()
                            .map(p -> p.getPacketId().substring(0, 8))
                            .toList()
            ));
        }
        return Map.of(
                "devices", deviceData,
                "idempotencyCacheSize", idempotency.size() // name kept for the dashboard: durable idempotency records
        );
    }

    @PostMapping("/mesh/gossip")
    public Map<String, Object> meshGossip() {
        MeshSimulatorService.GossipResult r = mesh.gossipOnce();
        return Map.of(
                "transfers", r.transfers(),
                "deviceCounts", r.deviceCounts()
        );
    }

    /**
     * "All bridge nodes simultaneously walk outside and get 4G." They all upload everything they hold.
     * If several bridges hold the same packet the server receives concurrent POSTs of the same
     * ciphertext and exactly one transaction results.
     */
    @PostMapping("/mesh/flush")
    public Map<String, Object> meshFlush() {
        List<MeshSimulatorService.BridgeUpload> uploads = mesh.collectBridgeUploads();

        List<Map<String, Object>> results = Collections.synchronizedList(new ArrayList<>());
        uploads.parallelStream().forEach(up -> {
            BridgeIngestionService.IngestResult r =
                    bridge.ingest(up.packet(), up.bridgeNodeId(), 5 - up.packet().getTtl());
            results.add(Map.of(
                    "bridgeNode", up.bridgeNodeId(),
                    "packetId", up.packet().getPacketId().substring(0, 8),
                    "outcome", r.outcome(),
                    "reason", r.reason() == null ? "" : r.reason(),
                    "transactionId", r.transactionId() == null ? -1 : r.transactionId()
            ));
        });

        return Map.of(
                "uploadsAttempted", uploads.size(),
                "results", results
        );
    }

    @PostMapping("/mesh/reset")
    public Map<String, Object> meshReset() {
        mesh.resetMesh();
        // Idempotency records are durable (they ARE the transactions) and intentionally not cleared.
        return Map.of("status", "mesh cleared (idempotency records are durable and were kept)");
    }

    // -------------------------------------------------------------- bridge

    /**
     * THE PRODUCTION ENDPOINT. A bridge node POSTs a packet here whenever it has internet.
     *
     * HTTP mapping:
     *   200  SETTLED | REJECTED (e.g. insufficient funds) | DUPLICATE_DROPPED (the original result is returned)
     *   400  undecryptable packet          401 invalid signature
     *   409  payment id reused with different content (replay / tampering)
     *   422  malformed / stale / future-dated / invalid payment
     *   429  rate limited (Retry-After)    503 transient failure: retrying the same request is safe
     */
    @PostMapping("/bridge/ingest")
    public ResponseEntity<?> ingest(
            @RequestHeader(value = "X-Bridge-Node-Id", defaultValue = "unknown") String bridgeNodeId,
            @RequestHeader(value = "X-Hop-Count", defaultValue = "0") int hopCount,
            @Valid @RequestBody MeshPacket packet,
            HttpServletRequest request) {

        BridgeIngestionService.IngestResult r =
                bridge.ingest(packet, bridgeNodeId, hopCount, request.getRemoteAddr());

        ErrorCode error = r.toErrorCode();
        if (error == null) {
            return ResponseEntity.ok(r);
        }
        ResponseEntity.BodyBuilder b = ResponseEntity.status(error.httpStatus());
        if (r.retryAfterSeconds() != null) {
            b.header("Retry-After", String.valueOf(r.retryAfterSeconds()));
        }
        List<String> details = new ArrayList<>();
        if (r.packetHash() != null) details.add("packetHash:" + r.packetHash());
        if (r.transactionId() != null) details.add("transactionId:" + r.transactionId());
        return b.body(ApiError.of(error, r.requestId(), details));
    }

    /**
     * Retry helper for a bridge whose response was lost: "what happened to the packet I sent?".
     * Looked up by the packet hash (SHA-256 of the ciphertext, unguessable). Reveals status only:
     * no accounts, no amounts.
     */
    @GetMapping("/transactions/by-packet/{packetHash}")
    public Map<String, Object> byPacket(@PathVariable String packetHash) {
        Transaction tx = idempotency.findByPacketHash(packetHash)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("transactionId", tx.getId());
        out.put("status", tx.getStatus());
        out.put("failureReason", tx.getFailureReason());
        out.put("completedAt", tx.getSettledAt());
        return out;
    }

    // ------------------------------------------------------------- accounts

    @GetMapping("/accounts")
    public List<Account> listAccounts() {
        return accountRepo.findAll();
    }

    @GetMapping("/transactions")
    public List<Transaction> listTransactions() {
        return txRepo.findTop20ByOrderByIdDesc();
    }

    // ---------------------------------------------------------------- audit

    /** Audit trail: for one transaction, for one packet, or the latest 100 events. */
    @GetMapping("/audit")
    public List<AuditEvent> audit(@RequestParam(required = false) Long transactionId,
                                  @RequestParam(required = false) String packetHash) {
        if (transactionId != null) return auditRepo.findByTransactionIdOrderByIdAsc(transactionId);
        if (packetHash != null) return auditRepo.findByPacketHashOrderByIdAsc(packetHash);
        return auditRepo.findTop100ByOrderByIdDesc();
    }
}
