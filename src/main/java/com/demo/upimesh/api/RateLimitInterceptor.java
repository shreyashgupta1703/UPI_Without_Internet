package com.demo.upimesh.api;

import com.demo.upimesh.core.OpsMetrics;
import com.demo.upimesh.ratelimit.AbuseProtection;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

@Component
public class RateLimitInterceptor implements HandlerInterceptor {

    private final AbuseProtection protection;
    private final OpsMetrics metrics;

    public RateLimitInterceptor(AbuseProtection protection, OpsMetrics metrics) {
        this.protection = protection;
        this.metrics = metrics;
    }

    @Override
    public boolean preHandle(HttpServletRequest request,
                             HttpServletResponse response,
                             Object handler) {

        String path = request.getRequestURI();

        if ("/api/health".equals(path)) {
            return true;
        }

        String ip = request.getRemoteAddr();
        long retryAfter;
        String kind;

        if ("/api/bridge/ingest".equals(path)) {
            kind = "ingest";
            retryAfter = protection.admitIngest(ip);

        } else if (AdminAuthInterceptor.isPublicPath(path)) {
            kind = "public";
            retryAfter = protection.admitPublic(ip);

        } else if (isKnownAdminPath(path)) {
            kind = "admin";
            retryAfter = protection.admitAdmin(ip);

        } else {
            // Unknown API path: let Spring handle it and return 404.
            return true;
        }

        if (retryAfter > 0) {
            metrics.increment("ratelimit.rejected." + kind);
            throw new ApiException(ErrorCode.RATE_LIMITED, retryAfter);
        }

        return true;
    }

    private static boolean isKnownAdminPath(String path) {
        return "/api/accounts".equals(path)
                || "/api/transactions".equals(path)
                || "/api/audit".equals(path)       // admin endpoints must be rate limited AND lockout-checked,
                || "/api/metrics".equals(path)     // otherwise the admin token can be guessed through them
                || path.startsWith("/api/admin/")
                || path.startsWith("/api/demo/")
                || path.startsWith("/api/mesh/");
    }
}
