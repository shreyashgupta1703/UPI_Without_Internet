package com.demo.upimesh.api;

import com.demo.upimesh.core.InputSanitizer;
import com.demo.upimesh.core.OpsMetrics;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;

/**
 * Correlation id + access log for every request.
 *
 * The id comes from the client's X-Request-Id header ONLY if it is a safe, bounded identifier
 * (prevents log injection); otherwise a UUID is generated. It is put in the logging MDC (so every log
 * line of the request carries it), echoed in the response header, stored in audit rows and included
 * in error bodies, so one id ties together a client report, the logs and the audit trail.
 *
 * The access log records method, path, status and latency. It never records headers, bodies, query
 * strings, ciphertext or tokens.
 */
@Component("upiRequestContextFilter")
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestContextFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-Request-Id";
    public static final String MDC_KEY = "requestId";

    private static final Logger log = LoggerFactory.getLogger("access");

    private final OpsMetrics metrics;

    public RequestContextFilter(OpsMetrics metrics) {
        this.metrics = metrics;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String requestId = InputSanitizer.safeId(request.getHeader(HEADER), null);
        if (requestId == null || requestId.length() < 8) {
            requestId = UUID.randomUUID().toString();
        }
        MDC.put(MDC_KEY, requestId);
        response.setHeader(HEADER, requestId);
        long t0 = System.nanoTime();
        try {
            chain.doFilter(request, response);
        } finally {
            long ms = (System.nanoTime() - t0) / 1_000_000;
            String path = printable(request.getRequestURI());
            metrics.observeLatency("http", ms);
            if (!"/api/health".equals(path)) {
                log.info("event=http method={} path={} status={} latencyMs={}",
                        request.getMethod(), path, response.getStatus(), ms);
            }
            MDC.remove(MDC_KEY);
        }
    }

    private static String printable(String s) {
        if (s == null) return "-";
        String t = s.length() > 120 ? s.substring(0, 120) : s;
        return t.replaceAll("[^\\x20-\\x7E]", "?");
    }
}
