package com.pppp.argusgate.center.api;

import java.util.List;
import java.util.UUID;

import com.pppp.argusgate.center.audit.AuditEvent;
import com.pppp.argusgate.center.audit.AuditService;
import com.pppp.argusgate.center.publication.PublicationService;
import com.pppp.argusgate.center.publication.PublicationStatusService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.pppp.argusgate.center.api.Views.AuditView;
import com.pppp.argusgate.center.api.Views.PageView;
import com.pppp.argusgate.center.api.Views.PublicationView;

@RestController
@RequestMapping("/api/v1")
public class PublicationController {

    private final PublicationService publications;
    private final PublicationStatusService status;
    private final AuditService audit;
    private final AdminRequestParser parser;

    public PublicationController(PublicationService publications, PublicationStatusService status,
                                 AuditService audit, AdminRequestParser parser) {
        this.publications = publications;
        this.status = status;
        this.audit = audit;
        this.parser = parser;
    }

    @GetMapping("/publication")
    public PublicationView publication() {
        return status.view();
    }

    @PostMapping("/publication/import-current")
    public ResponseEntity<String> importCurrent(@RequestBody byte[] body,
                                                @RequestHeader(value = "Idempotency-Key",
                                                        required = false) String idempotencyKey,
                                                HttpServletRequest request) {
        AdminRequestParser.ImportCommand command = parser.importCurrent(body);
        StoredResponse stored = publications.importCurrent(command.changeReason(),
                RequestContext.requestId(request), IdempotencyService.validateKey(idempotencyKey),
                IdempotencyService.requestHash(IdempotencyService.IMPORT, null, body));
        return ResponseEntity.status(stored.status()).contentType(MediaType.APPLICATION_JSON)
                .body(stored.body());
    }

    @GetMapping("/audit-events")
    public PageView<AuditView> auditEvents(@RequestParam(defaultValue = "0") int page,
                                           @RequestParam(defaultValue = "20") int size,
                                           @RequestParam(required = false) String action,
                                           @RequestParam(required = false) UUID versionId) {
        List<AuditEvent> events = audit.page(page, size, action, versionId);
        return new PageView<>(events.stream().map(PublicationController::view).toList(),
                page, size, audit.count(action, versionId));
    }

    private static AuditView view(AuditEvent event) {
        return new AuditView(event.id(), event.occurredAt(), event.actor(), event.action(),
                event.versionId(), event.sourceVersionId(), event.result(), event.requestId(),
                event.detailCode());
    }
}
