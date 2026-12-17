package com.demo.upimesh.core;

import java.util.regex.Pattern;

/** Sanitises client-supplied identifiers before they reach logs or the database. */
public final class InputSanitizer {

    private static final Pattern SAFE_ID = Pattern.compile("^[A-Za-z0-9._:-]{1,64}$");
    public static final int MAX_HOPS = 32;

    private InputSanitizer() {}

    /** Returns raw if it is a safe identifier, otherwise fallback (prevents log injection / oversized values). */
    public static String safeId(String raw, String fallback) {
        return raw != null && SAFE_ID.matcher(raw).matches() ? raw : fallback;
    }

    /** Hop count is informational and client-supplied (untrusted): clamp to a sane range. */
    public static int clampHops(int hops) {
        return Math.max(0, Math.min(MAX_HOPS, hops));
    }
}
