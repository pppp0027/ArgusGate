package com.pppp.argusgate.center;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.center.audit.AuditEvent;
import com.pppp.argusgate.center.audit.AuditRepository;
import com.pppp.argusgate.center.publication.PublicationRepository;
import com.pppp.argusgate.center.publication.PublicationWorker;
import com.pppp.argusgate.center.publication.PublishOutbox;
import com.pppp.argusgate.center.testing.CenterTestConfiguration;
import com.pppp.argusgate.center.testing.FakeRemoteConfig;
import com.pppp.argusgate.center.testing.MutableClock;
import com.pppp.argusgate.center.version.ConfigVersionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Import(CenterTestConfiguration.class)
class CenterApiIntegrationTest {

    static final String TOKEN = "Bearer test-admin-token";
    static final String VALID_CONFIG = """
            {"schemaVersion":1,"routes":[{"route-id":"demo","path-pattern":"/demo/**",
             "methods":["GET"],"auth-policy":"NONE","upstream-uri":"http://127.0.0.1:9000"}],
             "api-keys":[]}
            """;
    static final String SECOND_CONFIG = """
            {"schemaVersion":1,"routes":[{"route-id":"demo","path-pattern":"/demo/**",
             "methods":["GET"],"auth-policy":"NONE","upstream-uri":"http://127.0.0.1:9001"}],
             "api-keys":[]}
            """;

    @Autowired
    private MockMvc mvc;
    @Autowired
    private ObjectMapper mapper;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private FakeRemoteConfig remote;
    @Autowired
    private MutableClock clock;
    @Autowired
    private PublicationWorker worker;
    @Autowired
    private ConfigVersionRepository versions;
    @Autowired
    private PublicationRepository publications;
    @Autowired
    private AuditRepository audits;

    @BeforeEach
    void reset() {
        jdbc.update("DELETE FROM idempotency_record");
        jdbc.update("DELETE FROM audit_event");
        jdbc.update("DELETE FROM publish_outbox");
        jdbc.update("DELETE FROM config_version");
        jdbc.update("UPDATE version_sequence SET next_version_number = 1");
        jdbc.update("""
                UPDATE publication_state SET desired_version_id = NULL, desired_outbox_id = NULL,
                    confirmed_version_id = NULL, confirmed_nacos_md5 = NULL, active_outbox_id = NULL,
                    state_revision = 0, updated_by = 'system', updated_at = CURRENT_TIMESTAMP
                """);
        remote.reset();
        clock.set(Instant.parse("2026-01-01T00:00:00Z"));
    }

    @Test
    void rejectsMissingMalformedAndWrongTokens() throws Exception {
        String body = createBody("add", VALID_CONFIG);

        mvc.perform(post("/api/v1/config-versions").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/config-versions").header("Authorization", "Basic x")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/config-versions").header("Authorization", "Bearer wrong")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());

        List<AuditEvent> events = audits.page(0, 10);
        assertThat(events).extracting(AuditEvent::action).containsOnly(AuditEvent.SECURITY_REJECTED);
    }

    @Test
    void createsDraftAndOnlyExposesContentBehindAuthentication() throws Exception {
        String versionId = createDraft("add route", VALID_CONFIG, null);

        mvc.perform(get("/api/v1/config-versions").header("Authorization", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].versionId").value(versionId))
                .andExpect(jsonPath("$.items[0].content").doesNotExist())
                .andExpect(jsonPath("$.items[0].contentSha256").isNotEmpty());

        mvc.perform(get("/api/v1/config-versions/" + versionId).header("Authorization", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.desired").value(false))
                .andExpect(jsonPath("$.changeReason").value("add route"));

        mvc.perform(get("/api/v1/config-versions/" + versionId + "/content"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/config-versions/" + versionId + "/content")
                        .header("Authorization", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.routes[0].route-id").value("demo"));
    }

    @Test
    void rejectsDuplicateAndUnknownFieldsAtBothLevels() throws Exception {
        String duplicateOuter = """
                {"changeReason":"a","changeReason":"b","configuration":%s}
                """.formatted(VALID_CONFIG);
        mvc.perform(post("/api/v1/config-versions").header("Authorization", TOKEN)
                        .contentType(MediaType.APPLICATION_JSON).content(duplicateOuter))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        String unknownInner = """
                {"schemaVersion":1,"routes":[{"route-id":"demo","path-pattern":"/demo/**",
                 "methods":["GET"],"auth-policy":"NONE","upstream-uri":"http://127.0.0.1:9000",
                 "surprise":true}],"api-keys":[]}
                """;
        mvc.perform(post("/api/v1/config-versions").header("Authorization", TOKEN)
                        .contentType(MediaType.APPLICATION_JSON).content(createBody("a", unknownInner)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CONFIG_VALIDATION_FAILED"));

        String duplicateInner = """
                {"schemaVersion":1,"routes":[{"route-id":"demo","route-id":"other",
                 "path-pattern":"/demo/**","methods":["GET"],"auth-policy":"NONE",
                 "upstream-uri":"http://127.0.0.1:9000"}],"api-keys":[]}
                """;
        mvc.perform(post("/api/v1/config-versions").header("Authorization", TOKEN)
                        .contentType(MediaType.APPLICATION_JSON).content(createBody("a", duplicateInner)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CONFIG_VALIDATION_FAILED"));
    }

    @Test
    void rejectsOversizedBody() throws Exception {
        String large = "x".repeat(AdminBodyLimitFilterSize.MAX + 2048);
        String body = "{\"changeReason\":\"" + large + "\",\"configuration\":" + VALID_CONFIG + "}";

        mvc.perform(post("/api/v1/config-versions").header("Authorization", TOKEN)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.code").value("PAYLOAD_TOO_LARGE"));
    }

    @Test
    void rejectsInvalidPaginationAndUnknownVersion() throws Exception {
        mvc.perform(get("/api/v1/config-versions?page=-1").header("Authorization", TOKEN))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/config-versions?size=1000").header("Authorization", TOKEN))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/config-versions/00000000-0000-0000-0000-000000000000")
                        .header("Authorization", TOKEN))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("VERSION_NOT_FOUND"));
        mvc.perform(get("/api/v1/config-versions/not-a-uuid").header("Authorization", TOKEN))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    @Test
    void publishUsesRevisionControlAndSurvivesIdempotentRetry() throws Exception {
        String versionId = createDraft("add", VALID_CONFIG, "draft-key");
        String publishBody = "{\"expectedRevision\":0,\"changeReason\":\"release\"}";

        String first = mvc.perform(post("/api/v1/config-versions/" + versionId + "/publish")
                        .header("Authorization", TOKEN)
                        .header("Idempotency-Key", "publish-key")
                        .contentType(MediaType.APPLICATION_JSON).content(publishBody))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.stateRevision").value(1))
                .andExpect(jsonPath("$.unchanged").value(false))
                .andExpect(jsonPath("$.task.status").value("PENDING"))
                .andReturn().getResponse().getContentAsString();

        String replay = mvc.perform(post("/api/v1/config-versions/" + versionId + "/publish")
                        .header("Authorization", TOKEN)
                        .header("Idempotency-Key", "publish-key")
                        .contentType(MediaType.APPLICATION_JSON).content(publishBody))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        assertThat(replay).isEqualTo(first);
        assertThat(publications.countUnfinished()).isEqualTo(1);

        mvc.perform(post("/api/v1/config-versions/" + versionId + "/publish")
                        .header("Authorization", TOKEN)
                        .header("Idempotency-Key", "publish-other")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedRevision\":0,\"changeReason\":\"release again\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVISION_CONFLICT"));

        mvc.perform(post("/api/v1/config-versions/" + versionId + "/publish")
                        .header("Authorization", TOKEN)
                        .header("Idempotency-Key", "publish-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedRevision\":0,\"changeReason\":\"different\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));

        List<AuditEvent> rejected = audits.page(0, 20).stream()
                .filter(event -> AuditEvent.REJECTED.equals(event.result())).toList();
        assertThat(rejected).extracting(AuditEvent::detailCode).contains("REVISION_CONFLICT");
    }

    @Test
    void sameContentIsUnchangedOnlyAfterTheTaskIsConfirmed() throws Exception {
        String versionId = createDraft("add", VALID_CONFIG, null);
        publish(versionId, 0, null, status().isAccepted());

        publish(versionId, 1, null, status().isAccepted())
                .andExpect(jsonPath("$.unchanged").value(false));

        worker.runOnce();
        worker.runOnce();
        assertThat(publications.countUnfinished()).isZero();
        assertThat(remote.writes()).isEqualTo(1);

        publish(versionId, 2, null, status().isAccepted())
                .andExpect(jsonPath("$.unchanged").value(true))
                .andExpect(jsonPath("$.task").doesNotExist());
        assertThat(publications.countUnfinished()).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM publish_outbox", Long.class)).isEqualTo(2);
    }

    @Test
    void rollbackCreatesNewVersionAndNeverBypassesPublication() throws Exception {
        String versionId = createDraft("add", VALID_CONFIG, null);
        publish(versionId, 0, null, status().isAccepted());
        worker.runOnce();
        long versionCountBefore = versions.count();

        String rollbackBody = "{\"expectedRevision\":1,\"changeReason\":\"rollback\"}";
        String response = mvc.perform(post("/api/v1/config-versions/" + versionId + "/rollback")
                        .header("Authorization", TOKEN)
                        .contentType(MediaType.APPLICATION_JSON).content(rollbackBody))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.unchanged").value(false))
                .andExpect(jsonPath("$.task.status").value("PENDING"))
                .andReturn().getResponse().getContentAsString();

        assertThat(versions.count()).isEqualTo(versionCountBefore + 1);
        String newVersionId = mapper.readTree(response).get("versionId").asText();
        assertThat(newVersionId).isNotEqualTo(versionId);
        assertThat(versions.findById(java.util.UUID.fromString(newVersionId)).orElseThrow()
                .sourceVersionId()).hasToString(versionId);
    }

    @Test
    void importAdoptsRawRemoteMd5WithoutWritingAndRejectsSecondImport() throws Exception {
        String remoteContent = pretty(VALID_CONFIG);
        remote.setContent(remoteContent);

        mvc.perform(post("/api/v1/publication/import-current").header("Authorization", TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"changeReason\":\"adopt existing\"}"))
                .andExpect(status().isCreated());

        assertThat(remote.writes()).isZero();
        var state = publications.readState();
        assertThat(state.desiredVersionId()).isNotNull();
        assertThat(state.confirmedVersionId()).isEqualTo(state.desiredVersionId());
        assertThat(state.confirmedNacosMd5()).isEqualTo(PublicationStateMd5.md5(remoteContent));

        mvc.perform(post("/api/v1/publication/import-current").header("Authorization", TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"changeReason\":\"adopt again\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ALREADY_MANAGED"));
    }

    @Test
    void importFailsWhenRemoteReadFails() throws Exception {
        remote.enqueueReadFailure(FakeRemoteConfig.retryableFailure());

        mvc.perform(post("/api/v1/publication/import-current").header("Authorization", TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"changeReason\":\"adopt existing\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("INFRASTRUCTURE_UNAVAILABLE"));
        assertThat(versions.count()).isZero();
    }

    @Test
    void publicationEndpointExposesDesiredConfirmedAndBlockingState() throws Exception {
        String versionId = createDraft("add", VALID_CONFIG, null);
        publish(versionId, 0, null, status().isAccepted());

        mvc.perform(get("/api/v1/publication").header("Authorization", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stateRevision").value(1))
                .andExpect(jsonPath("$.desiredVersion.versionId").value(versionId))
                .andExpect(jsonPath("$.confirmedVersion").doesNotExist())
                .andExpect(jsonPath("$.task.status").value("PENDING"));

        worker.runOnce();

        mvc.perform(get("/api/v1/publication").header("Authorization", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.confirmedVersion.versionId").value(versionId))
                .andExpect(jsonPath("$.task.status").value("PUBLISHED"));
    }

    private String createDraft(String reason, String configuration, String idempotencyKey) throws Exception {
        var request = post("/api/v1/config-versions").header("Authorization", TOKEN)
                .contentType(MediaType.APPLICATION_JSON).content(createBody(reason, configuration));
        if (idempotencyKey != null) {
            request = request.header("Idempotency-Key", idempotencyKey);
        }
        String body = mvc.perform(request).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return mapper.readTree(body).get("versionId").asText();
    }

    private org.springframework.test.web.servlet.ResultActions publish(
            String versionId, long revision, String key,
            org.springframework.test.web.servlet.ResultMatcher expect) throws Exception {
        var request = post("/api/v1/config-versions/" + versionId + "/publish")
                .header("Authorization", TOKEN)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedRevision\":" + revision + ",\"changeReason\":\"release\"}");
        if (key != null) {
            request = request.header("Idempotency-Key", key);
        }
        return mvc.perform(request).andExpect(expect);
    }

    private static String createBody(String reason, String configuration) {
        return "{\"changeReason\":\"" + reason + "\",\"configuration\":" + configuration + "}";
    }

    private static String pretty(String json) throws Exception {
        return new ObjectMapper().writerWithDefaultPrettyPrinter()
                .writeValueAsString(new ObjectMapper().readTree(json));
    }

    /** Local constants keep the oversized-body test independent of filter internals. */
    static final class AdminBodyLimitFilterSize {
        static final int MAX = 1024 * 1024 + 8 * 1024;

        private AdminBodyLimitFilterSize() {
        }
    }

    static final class PublicationStateMd5 {
        private PublicationStateMd5() {
        }

        static String md5(String content) {
            return com.pppp.argusgate.center.publication.RemoteConfig.md5(content);
        }
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
