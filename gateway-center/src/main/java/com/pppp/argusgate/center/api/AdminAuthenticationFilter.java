package com.pppp.argusgate.center.api;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;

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

/** Management requests use a Bearer token or a short-lived console session. */
@Component
@Order(10)
public class AdminAuthenticationFilter extends OncePerRequestFilter {

    static final String BEARER = "argusgate.center.bearer";
    private final Map<String, FailureWindow> failures = new HashMap<>();
    private final Clock clock;
    private final byte[] expectedHash;
    private final AuditService audit;
    private final CenterJson json;

    public AdminAuthenticationFilter(CenterProperties properties, AuditService audit, CenterJson json, Clock clock) {
        this.clock = clock;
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
        response.setHeader("Cache-Control", "no-store");
        String requestId;
        try {
            requestId = RequestRules.requestId(request.getHeader("X-Request-Id"));
        } catch (ApiException exception) {
            RequestContext.writeError(response, json, HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "request is invalid", "X-Request-Id", java.util.UUID.randomUUID().toString());
            return;
        }
        request.setAttribute(RequestContext.REQUEST_ID_ATTRIBUTE, requestId);
        String header = request.getHeader("Authorization");
        boolean console = "1".equals(request.getHeader("X-ArgusGate-Console"));
        boolean login = "POST".equals(request.getMethod())
                && request.getRequestURI().equals(request.getContextPath() + ConsoleSessionController.PATH);
        if (login && !console) {
            RequestContext.writeError(response, json, HttpStatus.FORBIDDEN, "CONSOLE_HEADER_REQUIRED",
                    "console header required", null, requestId);
            return;
        }
        if (login) {
            int retryAfter = checkLogin(request.getRemoteAddr(), header);
            if (retryAfter > 0) {
                audit.recordRejected("anonymous", AuditEvent.LOGIN, null, null, requestId, "RATE_LIMITED");
                response.setIntHeader("Retry-After", retryAfter);
                RequestContext.writeError(response, json, HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED",
                        "too many login attempts", null, requestId);
                return;
            }
            if (retryAfter == 0) {
                request.setAttribute(ConsoleSessionController.LOGIN_CHECKED, true);
                filterChain.doFilter(request, response);
                return;
            }
        } else if (authorized(header)) {
            request.setAttribute(BEARER, true);
            filterChain.doFilter(request, response);
            return;
        } else if (header == null && ConsoleSessionController.expiry(request, clock.instant()) != null) {
            if (!console) {
                RequestContext.writeError(response, json, HttpStatus.FORBIDDEN, "CONSOLE_HEADER_REQUIRED",
                        "console header required", null, requestId);
                return;
            }
            filterChain.doFilter(request, response);
            return;
        }
        if (login || !console || header != null) {
            audit.recordRejected("anonymous", login ? AuditEvent.LOGIN : AuditEvent.SECURITY_REJECTED,
                    null, null, requestId, "AUTHENTICATION_FAILED");
        }
        RequestContext.writeError(response, json, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED",
                "unauthorized", null, requestId);
    }

    private record FailureWindow(Instant until, int count) {
    }

    /** Zero accepts the login, -1 rejects it, positive values give the retry delay. */
    private synchronized int checkLogin(String address, String header) {
        Instant now = clock.instant();
        failures.values().removeIf(window -> !now.isBefore(window.until()));
        FailureWindow window = failures.getOrDefault(address, new FailureWindow(now.plusSeconds(60), 0));
        if (window.count() >= 5 || (failures.size() >= 4096 && !failures.containsKey(address))) {
            return Math.max(1, (int) (window.until().getEpochSecond() - now.getEpochSecond()));
        }
        if (authorized(header)) {
            failures.remove(address);
            return 0;
        }
        failures.put(address, new FailureWindow(window.until(), window.count() + 1));
        return -1;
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
