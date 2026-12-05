package com.pppp.argusgate.core.invoker;

import java.net.URI;
import java.util.List;
import java.util.Map;

import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.model.auth.ApiKeyIdentity;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class HttpHeaderPolicyTest {

    private final HttpHeaderPolicy policy = new HttpHeaderPolicy();

    @Test
    void removesHopByHopAndConnectionNominatedHeadersAndRegeneratesForwardingHeaders() {
        Map<String, List<String>> headers = Map.ofEntries(
                Map.entry("Host", List.of("gateway.test:8080")),
                Map.entry("Connection", List.of("keep-alive, X-Internal")),
                Map.entry("X-Internal", List.of("secret")), Map.entry("Keep-Alive", List.of("timeout=5")),
                Map.entry("Transfer-Encoding", List.of("chunked")), Map.entry("Content-Length", List.of("999")),
                Map.entry("Proxy-Authorization", List.of("local-proxy-secret")),
                Map.entry("X-Forwarded-For", List.of("192.0.2.1")),
                Map.entry("Content-Type", List.of("application/json")), Map.entry("X-Custom", List.of("one", "two")));
        GatewayRequest request = new GatewayRequest("POST", URI.create("/api/echo"), headers,
                new byte[0], "127.0.0.1", "trace_test-1");
        Map<String, List<String>> forwarded = policy.requestHeaders(request, null);
        assertThat(forwarded).doesNotContainKeys("connection", "x-internal", "keep-alive", "transfer-encoding",
                "host", "content-length", "proxy-authorization");
        assertThat(forwarded).containsEntry("x-forwarded-for", List.of("192.0.2.1, 127.0.0.1"))
                .containsEntry("x-forwarded-host", List.of("gateway.test:8080"))
                .containsEntry("x-forwarded-proto", List.of("http"))
                .containsEntry("x-trace-id", List.of("trace_test-1"))
                .containsEntry("content-type", List.of("application/json"))
                .containsEntry("x-custom", List.of("one", "two"));
    }

    @Test
    void stripsCredentialAndForgedIdentityBeforeAddingTrustedIdentity() {
        GatewayRequest request = new GatewayRequest("GET", URI.create("/"), Map.of(
                "x-API-kEY", List.of("test-only-key"), "X-Gateway-Owner", List.of("forged"),
                "x-gateway-api-key-id", List.of("forged"),
                "Connection", List.of("X-Gateway-Owner, X-Gateway-Api-Key-Id")),
                new byte[0], "127.0.0.1", "trace");
        assertThat(policy.requestHeaders(request, null))
                .doesNotContainKeys("x-api-key", "x-gateway-owner", "x-gateway-api-key-id");
        assertThat(policy.requestHeaders(request, new ApiKeyIdentity("trusted", "owner")))
                .doesNotContainKey("x-api-key")
                .containsEntry("x-gateway-api-key-id", List.of("trusted"))
                .containsEntry("x-gateway-owner", List.of("owner"));
    }

    @Test
    void responseFilterPreservesContentLengthForHeadAndStripsHopByHop() {
        Map<String, List<String>> headers = Map.of("Content-Length", List.of("12"),
                "Connection", List.of("close"), "Upgrade", List.of("h2c"),
                "Content-Type", List.of("text/plain"));
        Map<String, List<String>> filtered = policy.responseHeaders(headers);
        assertThat(filtered).containsEntry("content-length", List.of("12"))
                .containsEntry("content-type", List.of("text/plain"))
                .doesNotContainKeys("connection", "upgrade");
    }

    @Test
    void missingForwardedForUsesClientAddressAndMissingHostOmitsForwardedHost() {
        GatewayRequest request = new GatewayRequest("GET", URI.create("/"), Map.of(),
                new byte[0], "127.0.0.1", "trace");
        Map<String, List<String>> forwarded = policy.requestHeaders(request, null);
        assertThat(forwarded).containsEntry("x-forwarded-for", List.of("127.0.0.1"))
                .doesNotContainKey("x-forwarded-host");
    }
}
