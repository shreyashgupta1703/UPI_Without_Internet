package com.demo.upimesh.core;

/** Masks personal identifiers for logs and user-facing text (never log a full VPA). */
public final class Masking {

    private Masking() {}

    /** alice@demo -> a***e@demo ; short names keep only the first character. */
    public static String maskVpa(String vpa) {
        if (vpa == null || vpa.isBlank()) return "***";
        int at = vpa.indexOf('@');
        if (at <= 0) return "***";
        String local = vpa.substring(0, at);
        String domain = vpa.substring(at);
        if (local.length() <= 2) return local.charAt(0) + "***" + domain;
        return local.charAt(0) + "***" + local.charAt(local.length() - 1) + domain;
    }

    /** First 12 hex characters of a hash: enough to correlate, useless to an attacker. */
    public static String abbreviateHash(String hash) {
        return hash == null ? "-" : hash.substring(0, Math.min(12, hash.length()));
    }
}
