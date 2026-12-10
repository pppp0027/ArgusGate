package com.pppp.argusgate.core.invoker.dubbo;

import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.core.request.GatewayRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DubboArgumentConverterTest {
    private final DubboArgumentConverter converter = new DubboArgumentConverter(new ObjectMapper());

    @ParameterizedTest @MethodSource("numbers")
    void convertsNumbersWithTheirConfiguredJavaTypes(String type, String json, Object expected) {
        assertThat(converter.convert(request("[" + json + "]"), List.of(type)).copy()).containsExactly(expected);
    }
    static Stream<Arguments> numbers() {
        return Stream.of(Arguments.of("byte", "127", (byte) 127), Arguments.of("short", "-32768", (short) -32768),
                Arguments.of("int", "2147483647", Integer.MAX_VALUE), Arguments.of("long", "9223372036854775807", Long.MAX_VALUE),
                Arguments.of("float", "1.25", 1.25f), Arguments.of("double", "1.25", 1.25d),
                Arguments.of("java.math.BigDecimal", "1234567890.123456789", new BigDecimal("1234567890.123456789")),
                Arguments.of("java.lang.Boolean", "true", true), Arguments.of("java.lang.String", "\"hello\"", "hello"));
    }

    @ParameterizedTest @MethodSource("invalid")
    void rejectsInvalidValuesWithoutExposingInput(String type, String json) {
        assertThatThrownBy(() -> converter.convert(request(json), List.of(type)))
                .isInstanceOfSatisfying(GatewayException.class, failure -> {
                    assertThat(failure.code()).isEqualTo(GatewayErrorCode.BAD_REQUEST);
                    assertThat(failure.getCause()).isNull();
                });
    }
    static Stream<Arguments> invalid() {
        return Stream.of(Arguments.of("byte", "[128]"), Arguments.of("short", "[-32769]"),
                Arguments.of("int", "[2147483648]"), Arguments.of("long", "[9223372036854775808]"),
                Arguments.of("int", "[1.5]"), Arguments.of("int", "[\"12\"]"), Arguments.of("boolean", "[\"true\"]"),
                Arguments.of("float", "[1e39]"), Arguments.of("double", "[1e309]"), Arguments.of("double", "[1e-400]"),
                Arguments.of("int", "[null]"), Arguments.of("java.lang.String", "[12]"),
                Arguments.of("java.util.List", "[{}]"), Arguments.of("java.util.Map", "[[]]"),
                Arguments.of("com.example.Dto", "[{\"class\":\"com.example.Other\"}]"),
                Arguments.of("com.example.Dto", "[{}]"), Arguments.of("int", "[]"),
                Arguments.of("int", "[1,2]"), Arguments.of("int", "{}"), Arguments.of("int", "["),
                Arguments.of("int", "[1] [2]"), Arguments.of("java.util.Map", "[{\"x\":1,\"x\":2}]"));
    }

    @Test void allowsEmptyAndNullReferenceArguments() {
        assertThat(converter.convert(request(""), List.of()).copy()).isEmpty();
        assertThat(converter.convert(request("[]"), List.of()).copy()).isEmpty();
        assertThat(converter.convert(request("[null,null]"), List.of("java.lang.Integer", "com.example.Dto")).copy())
                .containsExactly(null, null);
    }

    @Test @SuppressWarnings("unchecked") void everyAttemptOwnsNestedPojoListAndMapValues() {
        var arguments = converter.convert(request("[{\"class\":\"com.example.Dto\",\"items\":[{\"value\":1},null]}]"),
                List.of("com.example.Dto"));
        Map<String, Object> first = (Map<String, Object>) arguments.copy()[0];
        ((Map<String, Object>) ((List<?>) first.get("items")).get(0)).put("value", 99);
        first.put("class", "changed");
        Map<?, ?> second = (Map<?, ?>) arguments.copy()[0];
        assertThat(second.get("class")).isEqualTo("com.example.Dto");
        assertThat(((Map<?, ?>) ((List<?>) second.get("items")).get(0)).get("value")).isEqualTo(1);
    }

    @Test void rejectsNonJsonContentType() {
        GatewayRequest request = new GatewayRequest("POST", URI.create("/"), Map.of("Content-Type", List.of("text/plain")),
                "[1]".getBytes(StandardCharsets.UTF_8), "local", "trace");
        assertThatThrownBy(() -> converter.convert(request, List.of("int"))).isInstanceOf(GatewayException.class);
    }

    static GatewayRequest request(String body) {
        return new GatewayRequest("POST", URI.create("/"), Map.of("Content-Type", List.of("application/json")),
                body.getBytes(StandardCharsets.UTF_8), "local", "trace");
    }
}
