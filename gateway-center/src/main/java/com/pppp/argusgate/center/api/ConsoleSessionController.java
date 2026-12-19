package com.pppp.argusgate.center.api;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

import com.pppp.argusgate.center.audit.AuditEvent;
import com.pppp.argusgate.center.audit.AuditService;
import com.pppp.argusgate.center.config.CenterProperties;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(ConsoleSessionController.PATH)
public class ConsoleSessionController {

    static final String PATH = "/api/v1/console/session";
    static final String LOGIN_CHECKED = "argusgate.center.loginChecked";
    private static final String EXPIRES = "argusgate.center.expires";
    private static final Duration LIFETIME = Duration.ofMinutes(15);

    private final String actor;
    private final Clock clock;
    private final AuditService audit;

    public ConsoleSessionController(CenterProperties properties, Clock clock, AuditService audit) {
        this.actor = properties.getActor();
        this.clock = clock;
        this.audit = audit;
    }

    public record SessionView(String actor, Instant expiresAt, long remainingSeconds) {
    }

    @PostMapping
    public SessionView login(HttpServletRequest request) {
        if (!Boolean.TRUE.equals(request.getAttribute(LOGIN_CHECKED))) {
            throw ApiException.unauthorized();
        }
        audit.record(actor, AuditEvent.LOGIN, null, null, AuditEvent.SUCCEEDED,
                RequestContext.requestId(request), null);
        HttpSession previous = request.getSession(false);
        if (previous != null) {
            previous.invalidate();
        }
        Instant expires = clock.instant().plus(LIFETIME);
        request.getSession(true).setAttribute(EXPIRES, expires);
        return new SessionView(actor, expires, LIFETIME.toSeconds());
    }

    @GetMapping
    public SessionView status(HttpServletRequest request) {
        Instant now = clock.instant();
        Instant expires = expiry(request, now);
        if (expires == null) {
            throw ApiException.unauthorized();
        }
        return new SessionView(actor, expires, Duration.between(now, expires).toSeconds());
    }

    @DeleteMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void logout(HttpServletRequest request) {
        status(request);
        request.getSession(false).invalidate();
        audit.record(actor, AuditEvent.LOGOUT, null, null, AuditEvent.SUCCEEDED,
                RequestContext.requestId(request), null);
    }

    static Instant expiry(HttpServletRequest request, Instant now) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        try {
            if (session.getAttribute(EXPIRES) instanceof Instant expires) {
                if (now.isBefore(expires)) {
                    return expires;
                }
                session.invalidate();
            }
        } catch (IllegalStateException ignored) {
            // Another request invalidated this session concurrently.
        }
        return null;
    }
}
