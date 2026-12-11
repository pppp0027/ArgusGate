package com.pppp.argusgate.model.config;

import java.util.List;

import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.model.route.UpstreamTarget;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class GatewayConfigDocumentTest {

    @Test
    void derivesStableDigestsAndCountsFromCanonicalContent() {
        GatewayConfigJsonCodec codec = new GatewayConfigJsonCodec();
        GatewayConfigCandidate candidate = codec.parse("""
                {"schemaVersion":1,"routes":[
                  {"route-id":"b","path-pattern":"/b/**","methods":["GET"],"upstream-uri":"http://localhost","auth-policy":"NONE"},
                  {"route-id":"a","path-pattern":"/a/**","methods":["get","POST"],"upstream-uri":"http://localhost","auth-policy":"NONE"}
                ],"api-keys":[]}
                """);
        GatewayConfigDocument first = GatewayConfigDocument.from(candidate);
        GatewayConfigDocument second = GatewayConfigDocument.from(
                codec.parse(codec.write(candidate).replace("/a/**", "/a/**")));
        assertThat(first.content()).isEqualTo(second.content());
        assertThat(first.contentSha256()).isEqualTo(second.contentSha256());
        assertThat(first.contentMd5()).isEqualTo(second.contentMd5());
        assertThat(first.contentSha256()).matches("[0-9a-f]{64}");
        assertThat(first.contentMd5()).matches("[0-9a-f]{32}");
        assertThat(first.routeCount()).isEqualTo(2);
        assertThat(first.keyCount()).isZero();
        assertThat(GatewayConfigDocument.sha256(first.content())).isEqualTo(first.contentSha256());
        assertThat(GatewayConfigDocument.md5(first.content())).isEqualTo(first.contentMd5());
    }

    @Test
    void toStringNeverOutputsConfigurationContent() {
        GatewayConfigDocument document = GatewayConfigDocument.from(new GatewayConfigCandidate(List.of(
                new Route("demo", "/api/**", java.util.Set.of("GET"),
                        UpstreamTarget.parse(java.net.URI.create("http://localhost")), 0, AuthPolicy.NONE)),
                List.of()));
        assertThat(document.toString()).contains("GatewayConfigDocument", "routes=1")
                .doesNotContain(document.content()).doesNotContain("http://localhost");
    }
}
