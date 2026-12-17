package com.demo.upimesh.core;

import com.demo.upimesh.model.PaymentInstruction;

import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HexFormat;

/**
 * AUTHENTICATION + INTEGRITY of the payment instruction (Ed25519).
 *
 * Each account has a device public key registered with the server. The sender's
 * phone signs a canonical string of the payment fields with its private key.
 * Without this, anyone holding the (public!) server RSA key could forge a
 * payment from any VPA, because RSA-OAEP encryption to a public key proves
 * nothing about who encrypted.
 *
 * The signed canonical form is domain-separated and newline-delimited. Fields
 * are validated against strict regexes beforehand, and canonical() rejects any
 * field containing a line break, so two different payments can never share a
 * canonical string.
 *
 * Idempotency fingerprint (fingerprint()) is DIFFERENT from the signed string:
 * it excludes signedAt so that a client retry that re-signs the same intent
 * with a new timestamp is recognised as the same logical payment.
 */
public final class PaymentSigner {

    private static final String ALGORITHM = "Ed25519";
    private static final String SIGN_DOMAIN = "UPI-MESH-PAYMENT-V1";
    private static final String FINGERPRINT_DOMAIN = "UPI-MESH-INTENT-V1";

    private PaymentSigner() {}

    public static KeyPair generateKeyPair() {
        try {
            return KeyPairGenerator.getInstance(ALGORITHM).generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Ed25519 is not available in this JVM");
        }
    }

    public static String canonical(PaymentInstruction p) {
        requireNoLineBreaks(p.getSenderVpa(), p.getReceiverVpa(), p.getNonce());
        return SIGN_DOMAIN + "\n"
                + p.getSenderVpa() + "\n"
                + p.getReceiverVpa() + "\n"
                + p.getAmount().setScale(2, RoundingMode.UNNECESSARY).toPlainString() + "\n"
                + p.getNonce() + "\n"
                + p.getSignedAt();
    }

    public static String sign(PaymentInstruction p, PrivateKey key) {
        try {
            Signature s = Signature.getInstance(ALGORITHM);
            s.initSign(key);
            s.update(canonical(p).getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(s.sign());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Signing failed");
        }
    }

    /** Never throws for bad input: any malformed signature/key/payload simply does not verify. */
    public static boolean verify(PaymentInstruction p, PublicKey key) {
        try {
            byte[] sig = Base64.getDecoder().decode(p.getSignature());
            Signature s = Signature.getInstance(ALGORITHM);
            s.initVerify(key);
            s.update(canonical(p).getBytes(StandardCharsets.UTF_8));
            return s.verify(sig);
        } catch (GeneralSecurityException | RuntimeException e) {
            return false;
        }
    }

    public static String encodePublicKey(PublicKey key) {
        return Base64.getEncoder().encodeToString(key.getEncoded());
    }

    /** @throws IllegalArgumentException if the stored key is not a valid Ed25519 X.509 key */
    public static PublicKey decodePublicKey(String base64) {
        try {
            byte[] der = Base64.getDecoder().decode(base64);
            return KeyFactory.getInstance(ALGORITHM).generatePublic(new X509EncodedKeySpec(der));
        } catch (GeneralSecurityException | RuntimeException e) {
            throw new IllegalArgumentException("Invalid device public key");
        }
    }

    /** SHA-256 over the payment INTENT (sender, receiver, amount, nonce) - excludes timestamp and signature. */
    public static String fingerprint(PaymentInstruction p) {
        requireNoLineBreaks(p.getSenderVpa(), p.getReceiverVpa(), p.getNonce());
        String s = FINGERPRINT_DOMAIN + "\n" + p.getSenderVpa() + "\n" + p.getReceiverVpa() + "\n"
                + p.getAmount().setScale(2, RoundingMode.UNNECESSARY).toPlainString() + "\n" + p.getNonce();
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable");
        }
    }

    private static void requireNoLineBreaks(String... fields) {
        for (String f : fields) {
            if (f == null || f.indexOf('\n') >= 0 || f.indexOf('\r') >= 0) {
                throw new IllegalArgumentException("Field contains illegal characters");
            }
        }
    }
}
