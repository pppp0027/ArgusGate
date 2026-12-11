package com.pppp.argusgate.center.api;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AdminRequestParserTest {

    private final AdminRequestParser parser = new AdminRequestParser();

    @Test
    void capturesConfigurationWithoutBindingIt() {
        String body = """
                {"changeReason":"add route","configuration":
                 {"schemaVersion":1,"routes":[{"route-id":"a","path-pattern":"/a","methods":["GET"],
                  "upstream-uri":"http://127.0.0.1:9000"}],"api-keys":[]}}
                """;

        AdminRequestParser.CreateDraftCommand command = parser.createDraft(bytes(body));

        assertThat(command.changeReason()).isEqualTo("add route");
        assertThat(command.configurationJson()).contains("\"route-id\"");
        assertThat(command.configurationJson()).startsWith("{");
    }

    @Test
    void rejectsDuplicateOuterField() {
        String body = "{\"changeReason\":\"a\",\"changeReason\":\"b\",\"configuration\":{}}";

        assertBadRequest(() -> parser.createDraft(bytes(body)));
    }

    @Test
    void rejectsUnknownOuterField() {
        String body = "{\"changeReason\":\"a\",\"configuration\":{},\"unexpected\":true}";

        assertBadRequest(() -> parser.createDraft(bytes(body)));
    }

    @Test
    void rejectsTrailingContent() {
        String body = "{\"changeReason\":\"a\",\"configuration\":{}} trailing";

        assertBadRequest(() -> parser.createDraft(bytes(body)));
    }

    @Test
    void rejectsConfigurationThatIsNotAnObject() {
        String body = "{\"changeReason\":\"a\",\"configuration\":\"{}\"}";

        assertBadRequest(() -> parser.createDraft(bytes(body)));
    }

    @Test
    void requiresBothPublishFields() {
        assertBadRequest(() -> parser.publish(bytes("{\"expectedRevision\":1}")));
        assertBadRequest(() -> parser.publish(bytes("{\"changeReason\":\"a\"}")));
    }

    @Test
    void rejectsNonIntegerOrNegativeRevision() {
        assertBadRequest(() -> parser.publish(bytes(
                "{\"expectedRevision\":1.5,\"changeReason\":\"a\"}")));
        assertBadRequest(() -> parser.publish(bytes(
                "{\"expectedRevision\":-1,\"changeReason\":\"a\"}")));
    }

    @Test
    void acceptsPublishCommand() {
        AdminRequestParser.PublishCommand command = parser.publish(bytes(
                "{\"expectedRevision\":12,\"changeReason\":\"release\"}"));

        assertThat(command.expectedRevision()).isEqualTo(12L);
        assertThat(command.changeReason()).isEqualTo("release");
    }

    @Test
    void importRejectsUnknownField() {
        assertBadRequest(() -> parser.importCurrent(bytes(
                "{\"changeReason\":\"adopt\",\"expectedRevision\":0}")));
    }

    @Test
    void importAcceptsChangeReason() {
        assertThat(parser.importCurrent(bytes("{\"changeReason\":\"adopt\"}")).changeReason())
                .isEqualTo("adopt");
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static void assertBadRequest(org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOf(ApiException.class)
                .extracting(exception -> ((ApiException) exception).status().value())
                .isEqualTo(400);
    }
}
