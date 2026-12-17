package com.demo.upimesh.api;

import com.demo.upimesh.ratelimit.AbuseProtection;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

@Component
public class RateLimitInterceptor implements HandlerInterceptor {

    private final AbuseProtection protection;

    public RateLimitInterceptor(AbuseProtection protection) {
        this.protection = protection;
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

        if ("/api/bridge/ingest".equals(path)) {
            retryAfter = protection.admitIngest(ip);

        } else if (AdminAuthInterceptor.isPublicPath(path)) {
            retryAfter = protection.admitPublic(ip);

        } else if (isKnownAdminPath(path)) {
            retryAfter = protection.admitAdmin(ip);

        } else {
            // Unknown API path: let Spring handle it and return 404.
            return true;
        }

        if (retryAfter > 0) {
            throw new ApiException(ErrorCode.RATE_LIMITED, retryAfter);
        }

        return true;
    }

    private static boolean isKnownAdminPath(String path) {
        return "/api/accounts".equals(path)
                || "/api/transactions".equals(path)
                || path.startsWith("/api/admin/")
                || path.startsWith("/api/demo/")
                || path.startsWith("/api/mesh/");
    }
}
