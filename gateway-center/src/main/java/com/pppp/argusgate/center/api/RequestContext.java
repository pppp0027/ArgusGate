package com.pppp.argusgate.center.api;

import java.io.IOException;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;

/** Request-scoped correlation and safe error output shared by filters. */
public final class RequestContext {

    public static final String REQUEST_ID_ATTRIBUTE = "argusgate.center.requestId";

    private RequestContext() {
    }

    public static boolean isAdminPath(HttpServletRequest request) {
        String path = request.getServletPath();
        if (path.isEmpty()) {
            path = request.getRequestURI().substring(request.getContextPath().length());
        }
        return path.equals("/api/v1") || path.startsWith("/api/v1/");
    }

    public static String requestId(HttpServletRequest request) {
        Object value = request.getAttribute(REQUEST_ID_ATTRIBUTE);
        return value instanceof String requestId ? requestId : UUID.randomUUID().toString();
    }

    public static void writeError(HttpServletResponse response, CenterJson json, HttpStatus status,
                                  String code, String message, String field, String requestId)
            throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write(json.write(new ApiError(code, message, requestId, field)));
    }
}
