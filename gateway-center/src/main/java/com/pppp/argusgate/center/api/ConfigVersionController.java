package com.pppp.argusgate.center.api;

import java.util.List;
import java.util.UUID;

import com.pppp.argusgate.center.publication.PublicationService;
import com.pppp.argusgate.center.publication.PublicationStatusService;
import com.pppp.argusgate.center.version.ConfigVersionSummary;
import com.pppp.argusgate.center.version.ConsoleConfiguration;
import com.pppp.argusgate.center.version.VersionService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.pppp.argusgate.center.api.Views.PageView;
import com.pppp.argusgate.center.api.Views.VersionDetailView;
import com.pppp.argusgate.center.api.Views.VersionView;

@RestController
@RequestMapping("/api/v1/config-versions")
public class ConfigVersionController {

    private final ConsoleConfiguration console;
    private final VersionService versions;
    private final PublicationService publications;
    private final PublicationStatusService status;
    private final AdminRequestParser parser;

    public ConfigVersionController(VersionService versions, PublicationService publications,
                                   PublicationStatusService status, AdminRequestParser parser,
                                   ConsoleConfiguration console) {
        this.console = console;
        this.versions = versions;
        this.publications = publications;
        this.status = status;
        this.parser = parser;
    }

    @PostMapping
    public ResponseEntity<String> create(@RequestBody byte[] body,
                                         @RequestHeader(value = "Idempotency-Key", required = false)
                                         String idempotencyKey,
                                         @RequestHeader(value = "X-Base-Version", required = false) UUID base,
                                         HttpServletRequest request) {
        AdminRequestParser.CreateDraftCommand command = parser.createDraft(body);
        StoredResponse stored = versions.createDraft(console.restoreHashes(command.configurationJson(), base),
                command.changeReason(),
                RequestContext.requestId(request), IdempotencyService.validateKey(idempotencyKey),
                IdempotencyService.requestHash(IdempotencyService.CREATE_DRAFT, base, body));
        return response(stored);
    }

    @GetMapping
    public PageView<VersionView> list(@RequestParam(defaultValue = "0") int page,
                                      @RequestParam(defaultValue = "20") int size) {
        List<ConfigVersionSummary> items = versions.page(page, size);
        return new PageView<>(items.stream().map(VersionService::versionView).toList(),
                page, size, versions.count());
    }

    @GetMapping("/{versionId}")
    public VersionDetailView detail(@PathVariable UUID versionId) {
        return status.versionDetail(versions.summary(versionId));
    }

    @GetMapping("/{versionId}/content")
    public ResponseEntity<String> content(@PathVariable UUID versionId, HttpServletRequest request) {
        if (!Boolean.TRUE.equals(request.getAttribute(AdminAuthenticationFilter.BEARER))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "BEARER_REQUIRED", "bearer token required", null);
        }
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON)
                .body(versions.requireVersion(versionId).content());
    }

    @GetMapping("/{versionId}/preview")
    public ConsoleConfiguration.Preview preview(@PathVariable UUID versionId,
                                                @RequestParam(required = false) UUID compareTo) {
        return console.preview(versionId, compareTo);
    }

    @PostMapping("/validate")
    public ConsoleConfiguration.Preview validateDraft(@RequestBody byte[] body,
            @RequestHeader(value = "X-Base-Version", required = false) UUID base,
            @RequestParam(required = false) UUID compareTo) {
        AdminRequestParser.ValidateDraftCommand command = parser.validateDraft(body);
        return console.validate(command.configurationJson(), base, compareTo);
    }

    @PostMapping("/{versionId}/validate")
    public ResponseEntity<String> validate(@PathVariable UUID versionId, HttpServletRequest request) {
        return response(versions.validateVersion(versionId, RequestContext.requestId(request)));
    }

    @PostMapping("/{versionId}/publish")
    public ResponseEntity<String> publish(@PathVariable UUID versionId, @RequestBody byte[] body,
                                          @RequestHeader(value = "Idempotency-Key", required = false)
                                          String idempotencyKey,
                                          HttpServletRequest request) {
        AdminRequestParser.PublishCommand command = parser.publish(body);
        StoredResponse stored = publications.publish(versionId, command.expectedRevision(),
                command.changeReason(), RequestContext.requestId(request),
                IdempotencyService.validateKey(idempotencyKey),
                IdempotencyService.requestHash(IdempotencyService.PUBLISH, versionId, body));
        return response(stored);
    }

    @PostMapping("/{versionId}/rollback")
    public ResponseEntity<String> rollback(@PathVariable UUID versionId, @RequestBody byte[] body,
                                           @RequestHeader(value = "Idempotency-Key", required = false)
                                           String idempotencyKey,
                                           HttpServletRequest request) {
        AdminRequestParser.PublishCommand command = parser.publish(body);
        StoredResponse stored = publications.rollback(versionId, command.expectedRevision(),
                command.changeReason(), RequestContext.requestId(request),
                IdempotencyService.validateKey(idempotencyKey),
                IdempotencyService.requestHash(IdempotencyService.ROLLBACK, versionId, body));
        return response(stored);
    }

    private static ResponseEntity<String> response(StoredResponse stored) {
        return ResponseEntity.status(stored.status()).contentType(MediaType.APPLICATION_JSON)
                .body(stored.body());
    }
}
