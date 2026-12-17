package com.demo.upimesh.service;

import com.demo.upimesh.api.ApiException;
import com.demo.upimesh.api.ErrorCode;
import com.demo.upimesh.core.PaymentSigner;
import com.demo.upimesh.crypto.HybridCryptoService;
import com.demo.upimesh.crypto.ServerKeyHolder;
import com.demo.upimesh.model.Account;
import com.demo.upimesh.model.AccountRepository;
import com.demo.upimesh.model.MeshPacket;
import com.demo.upimesh.model.PaymentInstruction;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * DEMO ONLY. Simulates the sender's phone, which on a real device would hold the private signing key
 * in the secure enclave / Android Keystore. Here the "phones" are in-process: each demo account gets an
 * Ed25519 keypair at startup; the public half is registered on the account, the private half stays in
 * this map and never leaves the JVM.
 *
 * Disabled entirely when upi.demo.enabled=false (mandatory in production).
 */
@Service
public class DemoService {

    private static final Logger log = LoggerFactory.getLogger(DemoService.class);

    private final AccountRepository accounts;
    private final HybridCryptoService crypto;
    private final ServerKeyHolder serverKey;
    private final boolean demoEnabled;

    /** vpa -> simulated device private key */
    private final Map<String, PrivateKey> deviceKeys = new ConcurrentHashMap<>();

    public DemoService(AccountRepository accounts, HybridCryptoService crypto, ServerKeyHolder serverKey,
                       @Value("${upi.demo.enabled:true}") boolean demoEnabled) {
        this.accounts = accounts;
        this.crypto = crypto;
        this.serverKey = serverKey;
        this.demoEnabled = demoEnabled;
    }

    @PostConstruct
    public void seedAccounts() {
        if (!demoEnabled) {
            log.info("event=demo_disabled demo accounts and simulator endpoints are off");
            return;
        }
        ensureDemoAccount("alice@demo", "Alice", new BigDecimal("5000.00"));
        ensureDemoAccount("bob@demo",   "Bob",   new BigDecimal("1000.00"));
        ensureDemoAccount("carol@demo", "Carol", new BigDecimal("2500.00"));
        ensureDemoAccount("dave@demo",  "Dave",  new BigDecimal("500.00"));
        log.info("event=demo_seeded accounts=4");
    }

    /** Creates the account if missing (with the given balance); always (re)issues a simulated device key. */
    public Account ensureDemoAccount(String vpa, String holderName, BigDecimal balanceIfNew) {
        KeyPair kp = PaymentSigner.generateKeyPair();
        Account a = accounts.findById(vpa).orElseGet(() -> new Account(vpa, holderName, balanceIfNew));
        a.setDevicePublicKey(PaymentSigner.encodePublicKey(kp.getPublic()));
        a = accounts.save(a);
        deviceKeys.put(vpa, kp.getPrivate());
        return a;
    }

    /**
     * Simulates the sender's phone:
     *   1. Build a PaymentInstruction with a fresh nonce + signedAt.
     *   2. SIGN it with the device's private key (authentication + integrity).
     *   3. Encrypt with the server's public key (hybrid RSA-OAEP + AES-GCM), tagged with the key id.
     *   4. Wrap in a MeshPacket with a TTL.
     *
     * @param pin accepted for backward compatibility and ignored: PIN entry is a local device concern
     *            (it unlocks the signing key); the server authenticates by signature.
     */
    public MeshPacket createPacket(String senderVpa, String receiverVpa, BigDecimal amount,
                                   String pin, int ttl) {
        PaymentInstruction instruction = signedInstruction(senderVpa, receiverVpa, amount,
                UUID.randomUUID().toString(), Instant.now().toEpochMilli());
        return wrap(instruction, ttl);
    }

    /** Builds and signs an instruction with an explicit nonce/timestamp (used for retries and tests). */
    public PaymentInstruction signedInstruction(String senderVpa, String receiverVpa, BigDecimal amount,
                                                String nonce, long signedAtMillis) {
        PrivateKey key = deviceKeys.get(senderVpa);
        if (key == null) {
            throw new ApiException(ErrorCode.NOT_FOUND);
        }
        PaymentInstruction p = new PaymentInstruction(senderVpa, receiverVpa, amount, null, nonce, signedAtMillis);
        p.setSignature(PaymentSigner.sign(p, key));
        return p;
    }

    /** Encrypts an instruction for the server and wraps it in a fresh MeshPacket (new ciphertext every call). */
    public MeshPacket wrap(PaymentInstruction instruction, int ttl) {
        MeshPacket packet = new MeshPacket();
        packet.setPacketId(UUID.randomUUID().toString());
        packet.setTtl(ttl);
        packet.setCreatedAt(Instant.now().toEpochMilli());
        packet.setKeyId(serverKey.getKeyId());
        packet.setCiphertext(crypto.encrypt(instruction, serverKey.getPublicKey(), serverKey.getKeyId()));
        return packet;
    }
}
