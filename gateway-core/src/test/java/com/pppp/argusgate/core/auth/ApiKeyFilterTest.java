package com.pppp.argusgate.core.auth;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.request.RequestContext;
import com.pppp.argusgate.core.route.RouteMatch;
import com.pppp.argusgate.model.auth.ApiKey;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.Route;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ApiKeyFilterTest {

    private static final String TEST_KEY = "test-only-filter-key";

    @Test
    void publicRouteSkipsAuthenticationEntirely() throws Exception {
        AtomicBoolean nextCalled = new AtomicBoolean();
        RequestContext context = context(AuthPolicy.NONE, Map.of());
        new ApiKeyFilter(new ApiKeyAuthenticator(List.of(), Clock.systemUTC()))
                .filter(context, () -> {
                    nextCalled.set(true);
                    return CompletableFuture.completedFuture(new GatewayResponse(200, Map.of(), new byte[0]));
                }).join();
        assertThat(nextCalled).isTrue();
        assertThat(context.identity()).isNull();
        assertThat(context.authFailure()).isNull();
    }

    @Test
    void missingKeyOnProtectedRouteRejectsWithoutCallingNext() throws Exception {
        AtomicBoolean nextCalled = new AtomicBoolean();
        RequestContext context = context(AuthPolicy.API_KEY, Map.of());
        ApiKeyFilter filter = new ApiKeyFilter(new ApiKeyAuthenticator(List.of(), Clock.systemUTC()));
        assertThatThrownBy(() -> filter.filter(context, () -> {
            nextCalled.set(true);
            return CompletableFuture.completedFuture(new GatewayResponse(200, Map.of(), new byte[0]));
        })).isInstanceOfSatisfying(GatewayException.class,
                exception -> assertThat(exception.code()).isEqualTo(GatewayErrorCode.UNAUTHORIZED));
        assertThat(nextCalled).isFalse();
        assertThat(context.authFailure()).isEqualTo(ApiKeyAuthenticator.Failure.MISSING);
    }

    @Test
    void validKeySetsIdentityAndContinues() throws Exception {
        AtomicBoolean nextCalled = new AtomicBoolean();
        RequestContext context = context(AuthPolicy.API_KEY, Map.of("X-API-Key", List.of(TEST_KEY)));
        new ApiKeyFilter(authenticator("demo")).filter(context, () -> {
            nextCalled.set(true);
            return CompletableFuture.completedFuture(new GatewayResponse(200, Map.of(), new byte[0]));
        }).join();
        assertThat(nextCalled).isTrue();
        assertThat(context.identity().keyId()).isEqualTo("test-id");
        assertThat(context.identity().owner()).isEqualTo("test-owner");
        assertThat(context.authFailure()).isNull();
    }

    @Test
    void authenticatedKeyWithoutRoutePermissionRejectsWithForbidden() throws Exception {
        AtomicBoolean nextCalled = new AtomicBoolean();
        RequestContext context = context(AuthPolicy.API_KEY, Map.of("X-API-Key", List.of(TEST_KEY)));
        ApiKeyFilter filter = new ApiKeyFilter(authenticator("other"));
        assertThatThrownBy(() -> filter.filter(context, () -> {
            nextCalled.set(true);
            return CompletableFuture.completedFuture(new GatewayResponse(200, Map.of(), new byte[0]));
        })).isInstanceOfSatisfying(GatewayException.class,
                exception -> assertThat(exception.code()).isEqualTo(GatewayErrorCode.FORBIDDEN));
        assertThat(nextCalled).isFalse();
        assertThat(context.identity().keyId()).isEqualTo("test-id");
        assertThat(context.authFailure()).isEqualTo(ApiKeyAuthenticator.Failure.FORBIDDEN);
    }

    private ApiKeyAuthenticator authenticator(String allowedRoute) throws Exception {
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(TEST_KEY.getBytes(StandardCharsets.US_ASCII)));
        ApiKey key = new ApiKey("test-id", "test-owner", hash, ApiKey.Status.ACTIVE, null, Set.of(allowedRoute));
        return new ApiKeyAuthenticator(List.of(key), Clock.systemUTC());
    }

    private RequestContext context(AuthPolicy policy, Map<String, List<String>> headers) {
        Route route = new Route("demo", "/api/**", Set.of("GET"), URI.create("http://localhost"), 0, policy);
        RequestContext context = new RequestContext(new GatewayRequest("GET", URI.create("/api/echo"), headers,
                new byte[0], "127.0.0.1", "filter-test"));
        context.routeMatch(new RouteMatch(route, "/echo"));
        return context;
    }
}
