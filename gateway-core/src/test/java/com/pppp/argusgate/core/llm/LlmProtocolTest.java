package com.pppp.argusgate.core.llm;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.model.route.LlmModel;
import com.pppp.argusgate.model.route.UpstreamTarget;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmProtocolTest {
    private static final LlmModel.Deployment PRIMARY = new LlmModel.Deployment("provider", "internal");
    private static final UpstreamTarget.Llm TARGET = new UpstreamTarget.Llm(List.of(new LlmModel(
            "chat", PRIMARY, null, LlmModel.Quota.parse("OWNER", "DAILY", 500, 33), null)));
    private static final String PREFIX = """
            {"model":"chat","messages":[{"role":"user","content":"保密"}]
            """.strip();

    private ChatCompletions.Request parse(String query, byte[] body) {
        return ChatCompletions.INSTANCE.parse(new GatewayRequest("POST", URI.create("/v1/chat/completions" + query),
                Map.of("Content-Type", List.of("application/json; charset=utf-8")), body, "local", "test"), TARGET);
    }

    @Test
    void preservesDecimalsNestedToolsAndLargeIntegersAndReservesFromOriginalBytes() {
        byte[] input = (PREFIX + """
                ,"stream":true,"stream_options":{"other":12345678901234567890123456789,"include_usage":false},
                 "tools":[{"function":{"parameters":{"value":0.123456789012345678900}}}]}
                """).getBytes(StandardCharsets.UTF_8);
        var parsed = parse("", input);
        assertThat(parsed.reservedTokens()).isEqualTo((input.length + 3) / 4 + 16 + 33);
        assertThat(parsed.toString()).doesNotContain("保密");
        assertThat(new String(parsed.forDeployment(PRIMARY), StandardCharsets.UTF_8))
                .contains("\"model\":\"internal\"", "\"max_completion_tokens\":33", "\"include_usage\":true",
                        "\"other\":12345678901234567890123456789", "\"value\":0.123456789012345678900", "保密");
        var full = parse("", (PREFIX + ",\"max_tokens\":1}").getBytes(StandardCharsets.UTF_8));
        assertThat(new String(full.forDeployment(PRIMARY), StandardCharsets.UTF_8))
                .contains("\"max_tokens\":1").doesNotContain("stream_options", "max_completion_tokens");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"stream\":1", "\"max_tokens\":0", "\"n\":2", "\"n\":1.0",
            "\"max_completion_tokens\":34", "\"max_tokens\":1,\"max_completion_tokens\":2",
            "\"provider\":\"secret\"", "\"base_url\":\"secret\"", "\"apiKey\":\"secret\"",
            "\"stream\":true,\"stream_options\":null", "\"model\":\"chat\"", "\"nested\":{\"x\":1,\"x\":1}"})
    void rejectsControlsAndAmbiguity(String extra) {
        assertThatThrownBy(() -> parse("", (PREFIX + "," + extra + "}").getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(GatewayException.class).hasMessage("bad request");
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "{\"model\":\"chat\"}", "{\"model\":\"chat\",\"messages\":[]}",
            "{\"model\":\"chat\",\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"image_url\"}]}]}"})
    void rejectsInvalidMessageStructure(String body) {
        assertThatThrownBy(() -> parse("", body.getBytes(StandardCharsets.UTF_8))).hasMessage("bad request");
    }

    @Test
    void rejectsTargetOverrideTrailingDocumentsAndInvalidUtf8() {
        byte[] valid = (PREFIX + "}").getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> parse("?key=hidden", valid)).hasMessage("bad request");
        assertThatThrownBy(() -> parse("", (PREFIX + "} {}").getBytes(StandardCharsets.UTF_8))).hasMessage("bad request");
        assertThatThrownBy(() -> parse("", (PREFIX.replace("chat", "internal") + "}")
                .getBytes(StandardCharsets.UTF_8))).hasMessage("bad request");
        valid[valid.length - 6] = (byte) 255;
        assertThatThrownBy(() -> parse("", valid)).hasMessage("bad request");
    }

    @Test
    void componentSumWinsAndEachPriceRoundsUpSeparately() {
        TokenUsage usage = ChatCompletions.eventUsage("""
                {"usage":{"prompt_tokens":1,"completion_tokens":2,"total_tokens":4}}
                """);
        assertThat(usage.inconsistent()).isTrue();
        assertThat(usage.total()).isEqualTo(3);
        assertThat(usage.cost(1, 500001)).isEqualTo(new TokenUsage.Cost(3, false));
        assertThat(usage.cost(0, 0)).isEqualTo(new TokenUsage.Cost(0, false));
        assertThat(usage.cost(1, Long.MAX_VALUE)).isEqualTo(new TokenUsage.Cost(Long.MAX_VALUE, true));
        assertThat(ChatCompletions.eventUsage("""
                {"usage":{"prompt_tokens":9223372036854775807,"completion_tokens":1,"total_tokens":0}}
                """)).isNull();
    }
}
