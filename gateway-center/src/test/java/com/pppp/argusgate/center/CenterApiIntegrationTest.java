package com.pppp.argusgate.center;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.TypeMismatchDataAccessException;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {"argusgate.center.gateway-capabilities.llm=true",
        "argusgate.center.gateway-capabilities.llm-provider-ids=local"})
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
    @MockitoSpyBean
    private AuditRepository audits;
    @MockitoSpyBean
    private PlatformTransactionManager transactionManager;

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

    private static final String SESSION = "/api/v1/console/session";
    private static final String CONSOLE = "X-ArgusGate-Console";

    private MockHttpSession login() throws Exception {
        return (MockHttpSession) mvc.perform(post(SESSION).header(CONSOLE, "1").header("Authorization", TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.remainingSeconds").value(900))
                .andReturn().getRequest().getSession(false);
    }

    @Test
    void consoleSessionsExpireEvenWithActivityAndLogoutRevokesAccess() throws Exception {
        MockHttpSession first = login();
        mvc.perform(get("/api/v1/publication").session(first)).andExpect(status().isForbidden());
        clock.advance(Duration.ofMinutes(14));
        mvc.perform(get(SESSION).session(first).header(CONSOLE, "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.remainingSeconds").value(60));
        clock.advance(Duration.ofMinutes(1));
        mvc.perform(get("/api/v1/publication").session(first).header(CONSOLE, "1"))
                .andExpect(status().isUnauthorized());
        assertThat(first.isInvalid()).isTrue();
        MockHttpSession second = login();
        mvc.perform(delete(SESSION).session(second).header(CONSOLE, "1")).andExpect(status().isNoContent());
        assertThat(second.isInvalid()).isTrue();
        assertThat(audits.page(0, 10)).extracting(AuditEvent::action)
                .containsExactlyInAnyOrder(AuditEvent.LOGIN, AuditEvent.LOGIN, AuditEvent.LOGOUT);
    }

    @Test
    void loginFailureWindowLimitsAttemptsAndRecovers() throws Exception {
        for (int i = 0; i < 5; i++) {
            mvc.perform(post(SESSION).header(CONSOLE, "1").header("Authorization", "Bearer wrong"))
                    .andExpect(status().isUnauthorized());
        }
        mvc.perform(post(SESSION).header(CONSOLE, "1").header("Authorization", TOKEN))
                .andExpect(status().isTooManyRequests());
        assertThat(audits.page(0, 10)).extracting(AuditEvent::detailCode).contains("RATE_LIMITED");
        clock.advance(Duration.ofMinutes(1));
        login();
    }

    @Test
    void consolePreviewsHideHashesAndDraftsInheritOnlyMatchingKeys() throws Exception {
        String hash = "a".repeat(64);
        String config = VALID_CONFIG.replace("\"api-keys\":[]", """
                "api-keys":[{"key-id":"client","owner":"team","key-hash":"%s",
                "status":"ACTIVE","allowed-routes":["demo"]}]
                """.formatted(hash));
        String base = createDraft("initial", config, null);
        String rotated = createDraft("rotate", config.replace(hash, "b".repeat(64)), null);
        MockHttpSession session = login();
        String path = "/api/v1/config-versions";
        mvc.perform(get(path + "/" + base + "/content").session(session).header(CONSOLE, "1"))
                .andExpect(status().isForbidden());
        String preview = mvc.perform(get(path + "/" + rotated + "/preview").param("compareTo", base)
                        .session(session).header(CONSOLE, "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.changedKeyIds[0]").value("client"))
                .andReturn().getResponse().getContentAsString();
        assertThat(preview).doesNotContain("key-hash", hash, "b".repeat(64));
        String masked = mapper.readTree(preview).path("configuration").toString();
        mvc.perform(post(path + "/validate").header(CONSOLE, "1").session(session)
                        .header("X-Base-Version", base).contentType(MediaType.APPLICATION_JSON)
                        .content(createBody("new", masked.replace("client", "new-client"))))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("$.api-keys[0].key-hash"));
        mvc.perform(post(path + "/validate").header(CONSOLE, "1").session(session)
                        .header("X-Base-Version", base).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"configuration\":" + masked + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.configuration.api-keys[0].key-hash").doesNotExist());
        String draft = mvc.perform(post(path).header(CONSOLE, "1").session(session)
                        .header("X-Base-Version", base).contentType(MediaType.APPLICATION_JSON)
                        .content(createBody("copy", masked)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String id = mapper.readTree(draft).path("versionId").asText();
        assertThat(versions.findById(java.util.UUID.fromString(id)).orElseThrow().content()).contains(hash);
        mvc.perform(get("/api/v1/audit-events").session(session).header(CONSOLE, "1")
                        .param("versionId", id).param("action", "CREATE_DRAFT"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].versionId").value(id));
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

    private static String grayConfig(int points) {
        return """
                {"schemaVersion":1,"routes":[{"route-id":"demo","path-pattern":"/demo/**",
                 "methods":["GET"],"auth-policy":"NONE","upstream-uri":"lb://demo-provider",
                 "gray":{"baseline-version":"v1","candidate-version":"v2","key":"HEADER",
                         "header-name":"X-User-Id","candidate-basis-points":%d}}],"api-keys":[]}
                """.formatted(points);
    }

    @Test
    void validatesLlmProviderReferencesOnDraftPublishAndRollback() throws Exception {
        String config = """
                {"schemaVersion":1,"routes":[{"route-id":"chat","path-pattern":"/v1/chat/completions",
                "methods":["POST"],"auth-policy":"API_KEY","llm":{"models":[{"name":"chat",
                "primary":{"provider":"local","model":"test"},"quota":{"dimension":"OWNER","window":"DAILY",
                "token-limit":500,"max-output-tokens":10}}]}}],"api-keys":[{"key-id":"client","owner":"team",
                "status":"ACTIVE","key-hash":"%s","allowed-routes":["chat"]}]}
                """.formatted("0".repeat(64));
        String path = "$.routes[0].llm.models[0].primary.provider";
        String invalid = config.replace("local", "unknown");
        command("/config-versions", createBody("unknown", invalid), "llm-invalid")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value(path));
        command("/config-versions", createBody("credential", config.replace("\"provider\"",
                "\"api-key\":\"forbidden\",\"provider\"")), "llm-secret").andExpect(status().isBadRequest());
        String original = createDraft("chat", config, null);
        publish(original, 0, null, status().isAccepted());
        worker.runOnce();
        String content = remote.content();
        assertThat(content).contains("\"provider\":\"local\"").doesNotContain("forbidden", "base-url");
        String second = createDraft("limit", config.replace("500", "600"), null);
        jdbc.update("UPDATE config_version SET content = ? WHERE id = ?", invalid, second);
        publish(second, 1, null, status().isBadRequest()).andExpect(jsonPath("$.field").value(path));
        jdbc.update("UPDATE config_version SET content = ? WHERE id = ?", invalid, original);
        command("/config-versions/" + original + "/rollback",
                "{\"expectedRevision\":1,\"changeReason\":\"restore\"}", "llm-rollback")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value(path));
        assertThat(remote.writes()).isOne();
    }

    @Test
    void publishesCanonicalGrayPolicyAndRestoresThePreviousRatioViaOutbox() throws Exception {
        String first = createDraft("canary", grayConfig(1000), null);
        publish(first, 0, null, status().isAccepted());
        worker.runOnce();
        String original = remote.content();
        var gray = mapper.readTree(original).at("/routes/0/gray");
        assertThat(gray.path("fallback").asText()).isEqualTo("BASELINE");
        assertThat(gray.path("candidate-basis-points").asInt()).isEqualTo(1000);
        String second = createDraft("expand", grayConfig(5000), null);
        publish(second, 1, null, status().isAccepted());
        worker.runOnce();
        assertThat(mapper.readTree(remote.content()).at("/routes/0/gray/candidate-basis-points").asInt())
                .isEqualTo(5000);
        command("/config-versions/" + first + "/rollback",
                "{\"expectedRevision\":2,\"changeReason\":\"restore\"}", "gray-rollback")
                .andExpect(status().isAccepted());
        worker.runOnce();
        assertThat(remote.content()).isEqualTo(original);
        assertThat(remote.writes()).isEqualTo(3);
        assertThat(publications.countUnfinished()).isZero();
    }

    @Test
    void revalidatesInvalidGrayPolicyAtDraftPublishAndRollback() throws Exception {
        String invalid = grayConfig(10001);
        String path = "$.routes[0].gray.candidate-basis-points";
        command("/config-versions", createBody("invalid gray", invalid), "gray-invalid")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value(path));
        String versionId = createDraft("valid gray", grayConfig(1000), null);
        // Simulate a stored version no longer accepted by the current shared validator.
        jdbc.update("UPDATE config_version SET content = ? WHERE id = ?", invalid, versionId);
        publish(versionId, 0, null, status().isBadRequest()).andExpect(jsonPath("$.field").value(path));
        command("/config-versions/" + versionId + "/rollback",
                "{\"expectedRevision\":0,\"changeReason\":\"restore\"}", "gray-invalid-rollback")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value(path));
        assertThat(versions.count()).isEqualTo(1);
        assertThat(rowCount("publish_outbox")).isZero();
        assertThat(remote.writes()).isZero();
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

    @Test
    void publishIdempotencyBindsThePathTargetWithoutChangingStateOnConflict() throws Exception {
        String firstVersion = createDraft("first", VALID_CONFIG, null);
        String secondVersion = createDraft("second", SECOND_CONFIG, null);
        String body = "{\"expectedRevision\":0,\"changeReason\":\"release\"}";
        String first = command("/config-versions/" + firstVersion + "/publish", body, "target-publish")
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        var before = publications.readState();
        long tasks = rowCount("publish_outbox");

        command("/config-versions/" + secondVersion + "/publish", body, "target-publish")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));

        assertThat(publications.readState()).isEqualTo(before);
        assertThat(rowCount("publish_outbox")).isEqualTo(tasks);
        assertThat(versions.count()).isEqualTo(2);
        String replay = command("/config-versions/" + firstVersion + "/publish", body, "target-publish")
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        assertThat(replay).isEqualTo(first);
        assertThat(publications.readState()).isEqualTo(before);
        assertThat(rowCount("publish_outbox")).isEqualTo(tasks);
    }

    @Test
    void rollbackIdempotencyBindsThePathTargetAndReplaysOnlyItsOriginalVersion() throws Exception {
        String firstVersion = createDraft("first", VALID_CONFIG, null);
        String secondVersion = createDraft("second", SECOND_CONFIG, null);
        String body = "{\"expectedRevision\":0,\"changeReason\":\"restore\"}";
        String first = command("/config-versions/" + firstVersion + "/rollback", body, "target-rollback")
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        var before = publications.readState();
        long tasks = rowCount("publish_outbox");
        long versionCount = versions.count();

        command("/config-versions/" + secondVersion + "/rollback", body, "target-rollback")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        assertThat(versions.count()).isEqualTo(versionCount);
        assertThat(publications.readState()).isEqualTo(before);
        assertThat(rowCount("publish_outbox")).isEqualTo(tasks);

        String replay = command("/config-versions/" + firstVersion + "/rollback", body, "target-rollback")
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        assertThat(replay).isEqualTo(first);
        assertThat(versions.count()).isEqualTo(versionCount);
        assertThat(publications.readState()).isEqualTo(before);
        assertThat(rowCount("publish_outbox")).isEqualTo(tasks);
    }

    @Test
    void publishAndRollbackUsingTheSameKeyRemainSeparateOperations() throws Exception {
        String versionId = createDraft("first", VALID_CONFIG, null);
        String body = "{\"expectedRevision\":0,\"changeReason\":\"release\"}";
        command("/config-versions/" + versionId + "/publish", body, "operation-key")
                .andExpect(status().isAccepted());

        command("/config-versions/" + versionId + "/rollback", body, "operation-key")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVISION_CONFLICT"));
        assertThat(versions.count()).isEqualTo(1);
        assertThat(rowCount("publish_outbox")).isEqualTo(1);
    }

    @Test
    void createDraftReplaysExactRequestAndRejectsChangedBody() throws Exception {
        String body = createBody("draft", VALID_CONFIG);
        String first = command("/config-versions", body, "create-key")
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();

        String replay = command("/config-versions", body, "create-key")
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        assertThat(replay).isEqualTo(first);
        command("/config-versions", createBody("changed", VALID_CONFIG), "create-key")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        assertThat(versions.count()).isEqualTo(1);
        assertThat(rowCount("idempotency_record")).isEqualTo(1);
    }

    @Test
    void importReplaysWithoutReadingRemoteAndRejectsChangedBody() throws Exception {
        remote.setContent(VALID_CONFIG);
        String body = "{\"changeReason\":\"adopt\"}";
        String first = command("/publication/import-current", body, "import-key")
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        var before = publications.readState();
        remote.enqueueReadFailure(FakeRemoteConfig.retryableFailure());

        String replay = command("/publication/import-current", body, "import-key")
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        assertThat(replay).isEqualTo(first);
        command("/publication/import-current", "{\"changeReason\":\"changed\"}", "import-key")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        assertThat(publications.readState()).isEqualTo(before);
        assertThat(versions.count()).isEqualTo(1);
        assertThat(remote.writes()).isZero();
        // A fresh key consumes the still-pending failure, proving neither replay nor conflict read Nacos.
        command("/publication/import-current", body, "fresh-import-key")
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("INFRASTRUCTURE_UNAVAILABLE"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/config-versions", "/audit-events"})
    void extremePaginationReturnsEmptyItemsWithTheCorrectTotal(String path) throws Exception {
        createDraft("first", VALID_CONFIG, null);
        createDraft("second", SECOND_CONFIG, null);

        mvc.perform(get("/api/v1" + path).header("Authorization", TOKEN)
                        .param("page", String.valueOf(Integer.MAX_VALUE)).param("size", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty())
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.page").value(Integer.MAX_VALUE))
                .andExpect(jsonPath("$.size").value(100));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/config-versions", "/audit-events"})
    void paginationRejectsInvalidPageAndSizeWithSafeFields(String path) throws Exception {
        for (String[] parameters : List.of(new String[]{"-1", "20", "$.page"},
                new String[]{"0", "0", "$.size"}, new String[]{"0", "101", "$.size"},
                new String[]{"2147483648", "20", "$.page"},
                new String[]{"0", "2147483648", "$.size"},
                new String[]{"not-a-number", "20", "$.page"},
                new String[]{"0", "not-a-number", "$.size"})) {
            mvc.perform(get("/api/v1" + path).header("Authorization", TOKEN)
                            .param("page", parameters[0]).param("size", parameters[1]))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                    .andExpect(jsonPath("$.field").value(parameters[2]));
        }
    }

    @Test
    void rejectedAuditFailurePreservesConfigurationValidationError() throws Exception {
        failAuditWrites();
        String response = command("/config-versions", createBody("invalid",
                "{\"schemaVersion\":1,\"routes\":[],\"api-keys\":[]}"), "invalid-key")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CONFIG_VALIDATION_FAILED"))
                .andReturn().getResponse().getContentAsString();

        assertSafeAuditFailure(response);
        assertThat(versions.count()).isZero();
    }

    @Test
    void rejectedAuditFailurePreservesRevisionConflict() throws Exception {
        String version = createDraft("first", VALID_CONFIG, null);
        publish(version, 0, null, status().isAccepted());
        var before = publications.readState();
        failAuditWrites();

        String response = publish(version, 0, null, status().isConflict())
                .andExpect(jsonPath("$.code").value("REVISION_CONFLICT"))
                .andReturn().getResponse().getContentAsString();

        assertSafeAuditFailure(response);
        assertThat(publications.readState()).isEqualTo(before);
        assertThat(rowCount("publish_outbox")).isEqualTo(1);
    }

    @Test
    void rejectedAuditFailureStillRejectsUnauthorizedRequests() throws Exception {
        failAuditWrites();
        String response = mvc.perform(get("/api/v1/config-versions"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
                .andReturn().getResponse().getContentAsString();

        assertSafeAuditFailure(response);
        assertThat(versions.count()).isZero();
    }

    @Test
    void rejectedAuditFailurePreservesOriginalInfrastructureError() throws Exception {
        failAuditWrites();
        remote.enqueueReadFailure(FakeRemoteConfig.retryableFailure());

        String response = command("/publication/import-current", "{\"changeReason\":\"adopt\"}", null)
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("INFRASTRUCTURE_UNAVAILABLE"))
                .andReturn().getResponse().getContentAsString();
        assertSafeAuditFailure(response);
    }

    @Test
    void successfulDraftAuditFailureRollsBackVersionAndIdempotency() throws Exception {
        failAuditWrites();
        String response = command("/config-versions", createBody("draft", VALID_CONFIG), "audit-draft")
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("INFRASTRUCTURE_UNAVAILABLE"))
                .andReturn().getResponse().getContentAsString();

        assertSafeAuditFailure(response);
        assertThat(versions.count()).isZero();
        assertThat(rowCount("idempotency_record")).isZero();
        assertThat(rowCount("audit_event")).isZero();
        assertThat(rowCount("publish_outbox")).isZero();
    }

    @Test
    void successfulPublicationAuditFailureRollsBackStateOutboxAndIdempotency() throws Exception {
        String version = createDraft("first", VALID_CONFIG, null);
        var before = publications.readState();
        long auditCount = rowCount("audit_event");
        failAuditWrites();

        String response = publish(version, 0, "audit-publish", status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("INFRASTRUCTURE_UNAVAILABLE"))
                .andReturn().getResponse().getContentAsString();

        assertSafeAuditFailure(response);
        assertThat(publications.readState()).isEqualTo(before);
        assertThat(rowCount("publish_outbox")).isZero();
        assertThat(rowCount("idempotency_record")).isZero();
        assertThat(rowCount("audit_event")).isEqualTo(auditCount);
        assertThat(versions.count()).isEqualTo(1);
    }

    @Test
    void validateAuditFailureReturnsInfrastructureUnavailable() throws Exception {
        String version = createDraft("first", VALID_CONFIG, null);
        failAuditWrites();

        String response = mvc.perform(post("/api/v1/config-versions/" + version + "/validate")
                        .header("Authorization", TOKEN))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("INFRASTRUCTURE_UNAVAILABLE"))
                .andReturn().getResponse().getContentAsString();

        assertSafeAuditFailure(response);
    }

    @Test
    void transactionBeginFailureOnDraftReturnsInfrastructureUnavailableAndLeavesNoState() throws Exception {
        failTransactionBegin();

        String response = command("/config-versions", createBody("draft", VALID_CONFIG), "tx-draft")
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("INFRASTRUCTURE_UNAVAILABLE"))
                .andReturn().getResponse().getContentAsString();

        assertSafeTransactionFailure(response);
        assertThat(versions.count()).isZero();
        assertThat(rowCount("audit_event")).isZero();
        assertThat(rowCount("idempotency_record")).isZero();
        assertThat(rowCount("publish_outbox")).isZero();
    }

    @Test
    void transactionBeginFailureOnPublishAndRollbackLeavesStateUnchanged() throws Exception {
        String version = createDraft("first", VALID_CONFIG, null);
        var before = publications.readState();
        long auditCount = rowCount("audit_event");
        failTransactionBegin();

        String publishResponse = publish(version, 0, "tx-publish", status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("INFRASTRUCTURE_UNAVAILABLE"))
                .andReturn().getResponse().getContentAsString();
        assertSafeTransactionFailure(publishResponse);
        assertThat(publications.readState()).isEqualTo(before);
        assertThat(rowCount("publish_outbox")).isZero();
        assertThat(rowCount("idempotency_record")).isZero();
        assertThat(rowCount("audit_event")).isEqualTo(auditCount);
        assertThat(versions.count()).isEqualTo(1);

        String rollbackResponse = command("/config-versions/" + version + "/rollback",
                "{\"expectedRevision\":0,\"changeReason\":\"rollback\"}", "tx-rollback")
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("INFRASTRUCTURE_UNAVAILABLE"))
                .andReturn().getResponse().getContentAsString();
        assertSafeTransactionFailure(rollbackResponse);
        assertThat(publications.readState()).isEqualTo(before);
        assertThat(versions.count()).isEqualTo(1);
        assertThat(rowCount("publish_outbox")).isZero();
        assertThat(rowCount("idempotency_record")).isZero();
    }

    @Test
    void transactionBeginFailureOnImportLeavesNoStateAndValidationStillRejects() throws Exception {
        remote.setContent(VALID_CONFIG);
        failTransactionBegin();

        String importResponse = command("/publication/import-current",
                "{\"changeReason\":\"adopt\"}", "tx-import")
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("INFRASTRUCTURE_UNAVAILABLE"))
                .andReturn().getResponse().getContentAsString();
        assertSafeTransactionFailure(importResponse);
        assertThat(versions.count()).isZero();
        assertThat(rowCount("idempotency_record")).isZero();
        assertThat(remote.writes()).isZero();

        command("/config-versions", createBody("invalid",
                "{\"schemaVersion\":1,\"routes\":[],\"api-keys\":[]}"), "invalid-tx-key")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CONFIG_VALIDATION_FAILED"));
        assertThat(versions.count()).isZero();
    }

    @Test
    void integrityViolationDuringWriteReturnsInternalErrorWithoutPartialState() throws Exception {
        doThrow(new DataIntegrityViolationException(
                "password=FAKE_CONSTRAINT_PASSWORD jdbc:postgresql://private-host/private-db duplicate key"))
                .when(audits).append(any(), any(), any(), any(), any(), any(), any(), any(), any());

        String response = command("/config-versions", createBody("draft", VALID_CONFIG), "integrity-key")
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andReturn().getResponse().getContentAsString();

        assertThat(response).doesNotContain("FAKE_CONSTRAINT_PASSWORD", "jdbc:", "private-host", "duplicate key",
                "DataIntegrityViolationException");
        assertThat(versions.count()).isZero();
        assertThat(rowCount("idempotency_record")).isZero();
        assertThat(rowCount("audit_event")).isZero();
        assertThat(rowCount("publish_outbox")).isZero();
    }

    @Test
    void sqlMappingFailureDuringReadReturnsInternalErrorWithoutInternalDetails() throws Exception {
        doThrow(new TypeMismatchDataAccessException(
                "password=FAKE_SQL_PASSWORD jdbc:postgresql://private-host/private-db SQL SELECT"))
                .when(audits).page(anyLong(), anyInt());

        String response = mvc.perform(get("/api/v1/audit-events").header("Authorization", TOKEN))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andReturn().getResponse().getContentAsString();

        assertThat(response).doesNotContain("FAKE_SQL_PASSWORD", "jdbc:", "private-host", "SQL SELECT",
                "TypeMismatchDataAccessException");
    }

    @Test
    void centerRecoversAfterTransactionFailure() throws Exception {
        doThrow(new CannotCreateTransactionException(
                "password=FAKE_TX_PASSWORD jdbc:postgresql://private-host/private-db SQL SELECT"))
                .doCallRealMethod()
                .when(transactionManager).getTransaction(any());
        command("/config-versions", createBody("first", VALID_CONFIG), "tx-recover")
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("INFRASTRUCTURE_UNAVAILABLE"));
        assertThat(versions.count()).isZero();

        String version = createDraft("recovered", VALID_CONFIG, "tx-recover");
        assertThat(versions.count()).isEqualTo(1);
        assertThat(version).isNotBlank();
    }

    @Test
    void publishesExtendedFiveRouteLlmConfigRejectsInvalidThinkingAndRollsBackTo013() throws Exception {
        String keyHash = "a".repeat(64);
        String legacy013 = """
                {"schemaVersion":1,"routes":[
                  {"route-id":"llm-chat","path-pattern":"/v1/chat/completions","methods":["POST"],
                   "auth-policy":"API_KEY","llm":{"models":[{"name":"chat-basic",
                    "primary":{"provider":"local","model":"m1"},
                    "quota":{"dimension":"OWNER","window":"DAILY","token-limit":10000,"max-output-tokens":512}}]}}
                ],"api-keys":[{"key-id":"app","owner":"team","status":"ACTIVE","key-hash":"%s",
                  "allowed-routes":["llm-chat"]}]}
                """.formatted(keyHash);
        String extendedR5 = """
                {"schemaVersion":1,"routes":[
                  {"route-id":"llm-models","path-pattern":"/v1/models","methods":["GET"],
                   "auth-policy":"API_KEY","llm-catalog":true},
                  {"route-id":"llm-chat","path-pattern":"/v1/chat/completions","methods":["POST"],
                   "auth-policy":"API_KEY","max-request-size-bytes":23068672,
                   "llm":{"models":[{"name":"chat-vision","display-name":"Chat Vision","model-type":"chat",
                    "primary":{"provider":"local","model":"m1"},
                    "quota":{"dimension":"OWNER","window":"DAILY","token-limit":10000,"max-output-tokens":1024},
                    "capabilities":{"input-modalities":["text","image"],"output-modalities":["text"],
                     "context-window":64000,"tool-calling":true,
                     "thinking":{"mode":"OPTIONAL","supported-efforts":["low","high"],"default-effort":"none",
                      "compatible-with-tools":true}}}]}},
                  {"route-id":"llm-emb","path-pattern":"/v1/embeddings","methods":["POST"],
                   "auth-policy":"API_KEY","llm":{"models":[{"name":"emb-1","model-type":"embedding",
                    "primary":{"provider":"local","model":"e1"},
                    "quota":{"dimension":"OWNER","window":"DAILY","token-limit":50000},
                    "spec":{"dimension":1536}}]}},
                  {"route-id":"llm-rerank","path-pattern":"/v1/rerank","methods":["POST"],
                   "auth-policy":"API_KEY","llm":{"models":[{"name":"rerank-1","model-type":"rerank",
                    "primary":{"provider":"local","model":"r1"},
                    "quota":{"dimension":"OWNER","window":"DAILY","token-limit":50000},
                    "spec":{"max-documents":128}}]}},
                  {"route-id":"llm-img","path-pattern":"/v1/images/generations","methods":["POST"],
                   "auth-policy":"API_KEY","llm":{"models":[{"name":"img-1","model-type":"image_gen",
                    "primary":{"provider":"local","model":"i1"},
                    "quota":{"dimension":"OWNER","window":"DAILY","token-limit":50},
                    "spec":{"sizes":["1024x1024"],"qualities":["medium"],"max-images":2}}]}}
                ],"api-keys":[{"key-id":"app","owner":"team","status":"ACTIVE","key-hash":"%s",
                  "allowed-routes":["llm-models","llm-chat","llm-emb","llm-rerank","llm-img"]}]}
                """.formatted(keyHash);

        String v1 = createDraft("legacy-013", legacy013, "r5-legacy");
        publish(v1, 0, "r5-pub-1", status().isAccepted());
        worker.runOnce();

        String v2 = createDraft("extended-r5", extendedR5, "r5-ext");
        publish(v2, 1, "r5-pub-2", status().isAccepted());
        worker.runOnce();
        assertThat(remote.content()).contains("\"llm-catalog\":true", "\"model-type\":\"image_gen\"");

        String invalidNone = extendedR5.replace("\"mode\":\"OPTIONAL\"", "\"mode\":\"NONE\"");
        command("/config-versions", createBody("bad-none", invalidNone), "r5-bad-1")
                .andExpect(status().isBadRequest());
        String invalidAlwaysOn = extendedR5.replace("\"mode\":\"OPTIONAL\"", "\"mode\":\"ALWAYS_ON\"");
        command("/config-versions", createBody("bad-always", invalidAlwaysOn), "r5-bad-2")
                .andExpect(status().isBadRequest());
        String invalidLegacyOff = extendedR5.replace("\"default-effort\":\"none\"", "\"default-effort\":\"off\"");
        command("/config-versions", createBody("bad-off", invalidLegacyOff), "r5-bad-3")
                .andExpect(status().isBadRequest());

        command("/config-versions/" + v1 + "/rollback",
                "{\"expectedRevision\":2,\"changeReason\":\"rollback-to-013\"}", "r5-rollback")
                .andExpect(status().isAccepted());
        worker.runOnce();
        assertThat(remote.content()).contains("\"chat-basic\"").doesNotContain("\"llm-catalog\"");
    }

    private org.springframework.test.web.servlet.ResultActions command(String path, String body, String key)
            throws Exception {
        var request = post("/api/v1" + path).header("Authorization", TOKEN)
                .contentType(MediaType.APPLICATION_JSON).content(body);
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        return mvc.perform(request);
    }

    private long rowCount(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
    }

    private void failAuditWrites() {
        doThrow(new DataAccessResourceFailureException(
                "password=FAKE_AUDIT_PASSWORD jdbc:postgresql://private-host/private-db SQL INSERT"))
                .when(audits).append(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    private static void assertSafeAuditFailure(String response) {
        assertThat(response).doesNotContain("FAKE_AUDIT_PASSWORD", "jdbc:", "private-host", "SQL INSERT",
                "DataAccessResourceFailureException");
    }

    private void failTransactionBegin() {
        doThrow(new CannotCreateTransactionException(
                "password=FAKE_TX_PASSWORD jdbc:postgresql://private-host/private-db SQL SELECT"))
                .when(transactionManager).getTransaction(any());
    }

    private static void assertSafeTransactionFailure(String response) {
        assertThat(response).doesNotContain("FAKE_TX_PASSWORD", "jdbc:", "private-host", "SQL SELECT",
                "CannotCreateTransactionException", "FAKE_AUDIT_PASSWORD");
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
