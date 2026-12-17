package com.demo.upimesh.api;

import com.demo.upimesh.config.SecuritySettings;
import com.demo.upimesh.ratelimit.AbuseProtection;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.regex.Pattern;

/**
 * Protects every /api endpoint that is not on the explicit PUBLIC allow-list (deny by default):
 * demo/simulator controls, account and transaction listings, audit trail, metrics.
 *
 *  - Credential: header X-Admin-Token, compared in constant time (digest comparison).
 *  - Wrong token  => 401 and a failed attempt is recorded (lockout with backoff per IP).
 *  - Demo/simulator endpoints answer 404 when upi.demo.enabled=false.
 *  - If no admin token is configured: allowed in dev (so the demo dashboard works out of the box),
 *    never in prod (SecuritySettings refuses to start prod without a strong token).
 *
 * The public allow-list is matched on the exact raw URI; anything odd (double slashes, ';', '..', '%')
 * is NOT public and therefore needs the token, so path-normalisation tricks cannot widen access.
 *
 * Public endpoints are self-protecting: /api/bridge/ingest authenticates every packet by signature.
 */
@Component
public class AdminAuthInterceptor implements HandlerInterceptor {

    private static final Pattern PACKET_LOOKUP = Pattern.compile("^/api/transactions/by-packet/[0-9a-f]{64}$");

    private final SecuritySettings settings;
    private final AbuseProtection protection;
    private final boolean demoEnabled;

    public AdminAuthInterceptor(SecuritySettings settings, AbuseProtection protection,
                                @Value("${upi.demo.enabled:true}") boolean demoEnabled) {
        this.settings = settings;
        this.protection = protection;
        this.demoEnabled = demoEnabled;
    }

    public static boolean isPublicPath(String path) {
        return "/api/health".equals(path)
                || "/api/server-key".equals(path)
                || "/api/bridge/ingest".equals(path)
                || PACKET_LOOKUP.matcher(path).matches();
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String path = request.getRequestURI();

        if (!demoEnabled && (path.startsWith("/api/demo/") || path.startsWith("/api/mesh/"))) {
            throw new ApiException(ErrorCode.NOT_FOUND);
        }
        if (isPublicPath(path)) return true;

        if (!settings.hasAdminToken()) {
            if (settings.isProduction()) throw new ApiException(ErrorCode.UNAUTHORIZED); // unreachable: validated at startup
            return true; // dev convenience; documented
        }

        String ip = request.getRemoteAddr();
        String presented = request.getHeader("X-Admin-Token");
        if (presented == null || !constantTimeEquals(presented, settings.adminToken())) {
            protection.recordAdminFailure(ip);
            throw new ApiException(ErrorCode.UNAUTHORIZED);
        }
        protection.recordAdminSuccess(ip);
        return true;
    }

    /** Hash both sides to a fixed length first, so neither the content nor the LENGTH leaks through timing. */
    private static boolean constantTimeEquals(String a, String b) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            byte[] da = sha.digest(a.getBytes(StandardCharsets.UTF_8));
            byte[] db = sha.digest(b.getBytes(StandardCharsets.UTF_8));
            return MessageDigest.isEqual(da, db);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable");
        }
    }
}
