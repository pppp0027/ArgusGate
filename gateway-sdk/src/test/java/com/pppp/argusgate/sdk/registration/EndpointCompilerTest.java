package com.pppp.argusgate.sdk.registration;

import com.pppp.argusgate.sdk.annotation.ArgusGateProtocol;
import com.pppp.argusgate.sdk.config.ArgusGateSdkProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static com.pppp.argusgate.sdk.annotation.ArgusGateProtocol.DUBBO;
import static com.pppp.argusgate.sdk.annotation.ArgusGateProtocol.HTTP;
import static com.pppp.argusgate.sdk.annotation.ArgusGateProtocol.HTTPS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EndpointCompilerTest {
    private final EndpointCompiler compiler = new EndpointCompiler();
    private final ArgusGateSdkProperties properties = properties();

    @Test
    void compilesEffectiveDefaultsReservedMetadataAndVersion() {
        properties.getRegistration().setMetadata(Map.of("zone", "east", "owner", "team"));
        EndpointDefinition definition = endpoint("demo", HTTPS, "", "", "", "v1", "zone=west", "expression=a=b");
        ServiceEndpoint endpoint = compiler.compile(List.of(definition), properties, 8443).get(0);
        assertThat(endpoint.service()).isEqualTo("demo");
        assertThat(endpoint.protocol()).isEqualTo(HTTPS);
        assertThat(endpoint.group()).isEqualTo("DEFAULT_GROUP");
        assertThat(endpoint.ip()).isEqualTo("127.0.0.1");
        assertThat(endpoint.port()).isEqualTo(8443);
        assertThat(endpoint.weight()).isEqualTo(1.0);
        assertThat(endpoint.metadata()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "zone", "west", "owner", "team", "expression", "a=b", "scheme", "https",
                "argusgate.sdk.version", "1", "argusgate.service.version", "v1"));
        assertThat(endpoint.toString()).doesNotContain("west", "owner", "expression");
    }

    @Test
    void deduplicatesEffectivePropertiesIndependentlyOfDeclarationOrder() {
        properties.getRegistration().setMetadata(Map.of("zone", "east"));
        List<EndpointDefinition> definitions = List.of(
                endpoint("demo", HTTP, "", "", "", "", "a=one", "b=two"),
                endpoint("demo", HTTP, "DEFAULT_GROUP", "8080", "1.00", "", "b=two", "a=one", "zone=east"));
        assertThat(compiler.compile(definitions, properties, 8080)).hasSize(1);
        List<EndpointDefinition> reversed = new ArrayList<>(definitions);
        Collections.reverse(reversed);
        assertThat(compiler.compile(reversed, properties, 8080)).isEqualTo(compiler.compile(definitions, properties, 8080));
    }

    @Test
    void rejectsWeightVersionMetadataAndProtocolConflictsInEitherOrder() {
        EndpointDefinition first = endpoint("demo", DUBBO, "", "20880", "", "", "zone=east");
        for (EndpointDefinition conflicting : List.of(
                endpoint("demo", DUBBO, "", "20880", "2", "", "zone=east"),
                endpoint("demo", DUBBO, "", "20880", "", "v1", "zone=east"),
                endpoint("demo", DUBBO, "", "20880", "", "", "zone=west"),
                endpoint("demo", HTTP, "", "20880", "", "", "zone=east"))) {
            assertThatThrownBy(() -> compiler.compile(List.of(first, conflicting), properties, 20880))
                    .hasMessageContaining("conflicting").hasNoCause();
            assertThatThrownBy(() -> compiler.compile(List.of(conflicting, first), properties, 20880))
                    .hasMessageContaining("conflicting").hasNoCause();
        }
    }

    @Test
    void allowsMultipleDubboPortsAndSortsByEffectiveIdentity() {
        List<ServiceEndpoint> endpoints = compiler.compile(List.of(
                endpoint("z", DUBBO, "", "20880", "", ""),
                endpoint("a", HTTP, "z", "", "", ""),
                endpoint("a", DUBBO, "", "20881", "", ""),
                endpoint("a", DUBBO, "", "20880", "", ""),
                endpoint("a", HTTP, "a", "", "", "")), properties, 8080);
        assertThat(endpoints).extracting(ServiceEndpoint::service).containsExactly("a", "a", "a", "a", "z");
        assertThat(endpoints.subList(0, 2)).extracting(ServiceEndpoint::port).containsExactly(20880, 20881);
        assertThat(endpoints.subList(2, 4)).extracting(ServiceEndpoint::group).containsExactly("a", "z");
    }

    @Test
    void permitsPureDubboWithoutWebServerAndRequiresActualHttpPort() {
        assertThat(compiler.compile(List.of(endpoint("demo", DUBBO, "", "20880", "", "")), properties, null))
                .singleElement().extracting(ServiceEndpoint::port).isEqualTo(20880);
        for (ArgusGateProtocol protocol : List.of(HTTP, HTTPS)) {
            assertThatThrownBy(() -> compiler.compile(List.of(endpoint("demo", protocol, "", "8080", "", "")), properties, null))
                    .hasMessageContaining("actual main Web Server");
            assertThatThrownBy(() -> compiler.compile(List.of(endpoint("demo", protocol, "", "8081", "", "")), properties, 8080))
                    .hasMessageContaining("must equal");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "0", "65536", "-1", "+80", " 80", "80 ", "80.0", "secret-invalid-port", "9999999999999"})
    void rejectsInvalidDubboPortsSafely(String port) {
        assertThatThrownBy(() -> compiler.compile(List.of(endpoint("demo", DUBBO, "", port, "", "")), properties, null))
                .hasMessageContaining("annotation.port").hasMessageNotContaining("secret-invalid-port").hasNoCause();
    }

    @Test
    void acceptsPortAndVersionBoundariesAndOmitsEmptyVersion() {
        List<ServiceEndpoint> endpoints = compiler.compile(List.of(
                endpoint("a", DUBBO, "", "1", "", "v"),
                endpoint("a", DUBBO, "", "65535", "", "v".repeat(128)),
                endpoint("b", DUBBO, "", "20880", "", "")), properties, null);
        assertThat(endpoints.get(0).metadata()).containsEntry("argusgate.service.version", "v");
        assertThat(endpoints.get(1).metadata()).containsEntry("argusgate.service.version", "v".repeat(128));
        assertThat(endpoints.get(2).metadata()).doesNotContainKey("argusgate.service.version");
    }

    @ParameterizedTest
    @ValueSource(strings = {" ", "a b", "a\nb", "a\u0001b", "a b"})
    void rejectsWhitespaceAndControlInVersion(String version) {
        assertThatThrownBy(() -> compiler.compile(List.of(endpoint("demo", DUBBO, "", "20880", "", version)), properties, null))
                .hasMessageContaining("annotation.version").hasNoCause();
    }

    @Test
    void rejectsLongVersionAndInvalidNamesGroupsAndWeights() {
        assertThatThrownBy(() -> compiler.compile(List.of(endpoint("demo", DUBBO, "", "20880", "", "v".repeat(129))), properties, null))
                .hasMessageContaining("annotation.version");
        for (String name : List.of("", "a/b", "a b", "secret-service@host")) {
            assertThatThrownBy(() -> compiler.compile(List.of(endpoint(name, DUBBO, "", "20880", "", "")), properties, null))
                    .hasMessageContaining("annotation.service").hasMessageNotContaining("secret-service@host");
        }
        assertThatThrownBy(() -> compiler.compile(List.of(endpoint("demo", DUBBO, "a/b", "20880", "", "")), properties, null))
                .hasMessageContaining("registration.group");
        for (String weight : List.of("0", "-1", "NaN", "Infinity", "1e999", "word", " 1 ")) {
            assertThatThrownBy(() -> compiler.compile(List.of(endpoint("demo", DUBBO, "", "20880", weight, "")), properties, null))
                    .hasMessageContaining("weight").hasNoCause();
        }
    }

    @Test
    void enforcesSeparateAndMergedMetadataLimitsWithReservedEntriesOutsideQuota() {
        Map<String, String> defaults = new LinkedHashMap<>();
        IntStream.range(0, 16).forEach(i -> defaults.put("k" + i, "default"));
        properties.getRegistration().setMetadata(defaults);
        String[] overrides = IntStream.range(0, 16).mapToObj(i -> "k" + i + "=annotation").toArray(String[]::new);
        ServiceEndpoint endpoint = compiler.compile(List.of(endpoint("demo", DUBBO, "", "20880", "", "v1", overrides)), properties, null).get(0);
        assertThat(endpoint.metadata()).hasSize(19).containsEntry("k0", "annotation");
        assertThatThrownBy(() -> compiler.compile(List.of(endpoint("demo", DUBBO, "", "20880", "", "", "extra=v")), properties, null))
                .hasMessageContaining("at most 16");
        properties.getRegistration().setMetadata(Map.of());
        String[] tooMany = IntStream.range(0, 17).mapToObj(i -> "k" + i + "=v").toArray(String[]::new);
        assertThatThrownBy(() -> compiler.compile(List.of(endpoint("demo", DUBBO, "", "20880", "", "", tooMany)), properties, null))
                .hasMessageContaining("at most 16");
        defaults.put("overflow", "default");
        properties.getRegistration().setMetadata(defaults);
        assertThatThrownBy(() -> compiler.compile(List.of(endpoint("demo", DUBBO, "", "20880", "", "", overrides)), properties, null))
                .hasMessageContaining("at most 16");
    }

    @Test
    void rejectsDuplicateMalformedReservedAndInvalidMetadataWithoutHidingInvalidDefaults() {
        for (String[] entries : List.of(
                new String[]{"a=one", "a=two"}, new String[]{"a=one", "a=one"}, new String[]{"missing-separator"},
                new String[]{"=v"}, new String[]{"k="}, new String[]{"k=two words"}, new String[]{"k=v\u0001"},
                new String[]{"k".repeat(65) + "=v"}, new String[]{"k=" + "v".repeat(129)},
                new String[]{"scheme=dubbo"}, new String[]{"argusgate.sdk.version=1"},
                new String[]{"argusgate.service.version=v1"})) {
            assertThatThrownBy(() -> compiler.compile(List.of(endpoint("demo", DUBBO, "", "20880", "", "", entries)), properties, null))
                    .hasMessageContaining("metadata").hasNoCause();
        }
        properties.getRegistration().setMetadata(Map.of("zone", "invalid default"));
        assertThatThrownBy(() -> compiler.compile(List.of(endpoint("demo", DUBBO, "", "20880", "", "", "zone=valid")), properties, null))
                .hasMessageContaining("metadata");
        properties.getRegistration().setMetadata(Map.of("scheme", "dubbo"));
        assertThatThrownBy(() -> compiler.compile(List.of(endpoint("demo", DUBBO, "", "20880", "", "")), properties, null))
                .hasMessageContaining("reserved");
    }

    @Test
    void endpointsDefinitionsAndReturnedListsDefensivelyCopyCollections() {
        List<String> source = new ArrayList<>(List.of("zone=east"));
        EndpointDefinition definition = new EndpointDefinition("demo", DUBBO, "", "20880", "", "", source);
        source.clear();
        assertThat(definition.metadata()).containsExactly("zone=east");
        assertThatThrownBy(() -> definition.metadata().add("x=y")).isInstanceOf(UnsupportedOperationException.class);
        Map<String, String> metadata = new LinkedHashMap<>(Map.of("secret", "sensitive-value"));
        ServiceEndpoint endpoint = new ServiceEndpoint("demo", DUBBO, "group", "127.0.0.1", 20880, 1, metadata);
        metadata.clear();
        assertThat(endpoint.metadata()).containsEntry("secret", "sensitive-value");
        assertThat(endpoint.toString()).doesNotContain("secret", "sensitive-value");
        assertThat(definition.toString()).doesNotContain("zone", "east");
        assertThatThrownBy(() -> endpoint.metadata().put("x", "y")).isInstanceOf(UnsupportedOperationException.class);
        List<ServiceEndpoint> result = compiler.compile(List.of(definition), properties, null);
        assertThatThrownBy(result::clear).isInstanceOf(UnsupportedOperationException.class);
        properties.getRegistration().getMetadata().put("late", "change");
        assertThat(result.get(0).metadata()).doesNotContainKey("late");
    }

    @Test
    void rejectsNoEndpointsRegardlessOfBestEffort() {
        properties.setFailFast(false);
        assertThatThrownBy(() -> compiler.compile(List.of(), properties, null)).hasMessageContaining("at least one");
        assertThatCode(() -> compiler.compile(List.of(endpoint("demo", DUBBO, "", "20880", "", "")), properties, null))
                .doesNotThrowAnyException();
    }

    private static EndpointDefinition endpoint(String service, ArgusGateProtocol protocol, String group,
                                               String port, String weight, String version, String... metadata) {
        return new EndpointDefinition(service, protocol, group, port, weight, version, List.of(metadata));
    }

    private static ArgusGateSdkProperties properties() {
        ArgusGateSdkProperties properties = new ArgusGateSdkProperties();
        properties.getRegistration().setIp("127.0.0.1");
        return properties;
    }
}
