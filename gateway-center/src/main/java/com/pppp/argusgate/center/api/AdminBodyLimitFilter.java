package com.pppp.argusgate.center.api;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Bounds every admin request body, including chunked requests without Content-Length, and caches
 * the accepted bytes for the strict request parser.
 */
@Component
@Order(20)
public class AdminBodyLimitFilter extends OncePerRequestFilter {

    public static final int MAX_BODY_BYTES = 1024 * 1024 + 8 * 1024;

    private final CenterJson json;

    public AdminBodyLimitFilter(CenterJson json) {
        this.json = json;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !"POST".equalsIgnoreCase(request.getMethod()) || !RequestContext.isAdminPath(request);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        if (request.getContentLengthLong() > MAX_BODY_BYTES) {
            tooLarge(response, request);
            return;
        }
        byte[] body;
        try {
            body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        } catch (IOException exception) {
            RequestContext.writeError(response, json, HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "request is invalid", null, RequestContext.requestId(request));
            return;
        }
        if (body.length > MAX_BODY_BYTES) {
            tooLarge(response, request);
            return;
        }
        filterChain.doFilter(new CachedBodyRequest(request, body), response);
    }

    private void tooLarge(HttpServletResponse response, HttpServletRequest request) throws IOException {
        RequestContext.writeError(response, json, HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE",
                "request body is too large", null, RequestContext.requestId(request));
    }
}
