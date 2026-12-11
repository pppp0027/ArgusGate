package com.pppp.argusgate.center.api;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import com.pppp.argusgate.center.audit.AuditEvent;
import com.pppp.argusgate.center.audit.AuditService;
import com.pppp.argusgate.center.config.CenterProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Constant-time admin bearer authentication for every management endpoint. */
@Component
@Order(10)
public class AdminAuthenticationFilter extends OncePerRequestFilter {

    private final byte[] expectedHash;
    private final AuditService audit;
    private final CenterJson json;

    public AdminAuthenticationFilter(CenterProperties properties, AuditService audit, CenterJson json) {
        if (properties.getAdminTokenHash() == null || !properties.getAdminTokenHash().matches("[0-9a-f]{64}")) {
            throw new IllegalStateException("ArgusGate Center admin token hash must be configured");
        }
        this.expectedHash = HexFormat.of().parseHex(properties.getAdminTokenHash());
        this.audit = audit;
        this.json = json;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !RequestContext.isAdminPath(request);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String requestId;
        try {
            requestId = RequestRules.requestId(request.getHeader("X-Request-Id"));
        } catch (ApiException exception) {
            RequestContext.writeError(response, json, HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "request is invalid", "X-Request-Id", java.util.UUID.randomUUID().toString());
            return;
        }
        request.setAttribute(RequestContext.REQUEST_ID_ATTRIBUTE, requestId);
        if (authorized(request.getHeader("Authorization"))) {
            filterChain.doFilter(request, response);
            return;
        }
        try {
            audit.recordRejected("anonymous", AuditEvent.SECURITY_REJECTED, null, null, requestId,
                    "AUTHENTICATION_FAILED");
        } catch (RuntimeException ignored) {
            // Authentication still fails closed when audit persistence is unavailable.
        }
        RequestContext.writeError(response, json, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED",
                "unauthorized", null, requestId);
    }

    private boolean authorized(String header) {
        if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return false;
        }
        String token = header.substring(7).trim();
        if (token.isEmpty() || token.length() > 512) {
            return false;
        }
        return MessageDigest.isEqual(expectedHash, digest(token));
    }

    private static byte[] digest(String token) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is required by Java 17");
        }
    }
}
