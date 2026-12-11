package com.pppp.argusgate.core.invoker.dubbo;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.model.config.GatewayConfigCapabilities;
import com.pppp.argusgate.core.config.GatewayConfigStore;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.error.GatewayException;
import com.pppp.argusgate.core.invoker.AttemptTiming;
import com.pppp.argusgate.core.invoker.ResolvedTarget;
import com.pppp.argusgate.core.invoker.UpstreamCallException;
import com.pppp.argusgate.core.resilience.AttemptFailureKind;
import com.pppp.argusgate.core.registry.ServiceDirectory;
import com.pppp.argusgate.core.registry.UpstreamInstance;
import com.pppp.argusgate.core.request.GatewayRequest;
import com.pppp.argusgate.core.request.RequestContext;
import com.pppp.argusgate.core.route.RouteMatch;
import com.pppp.argusgate.model.auth.ApiKeyIdentity;
import com.pppp.argusgate.model.config.GatewayConfigCandidate;
import com.pppp.argusgate.model.route.AuthPolicy;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.model.route.UpstreamTarget;
import org.apache.dubbo.remoting.RemotingException;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.service.GenericService;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DubboUpstreamInvokerTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(2);

    @Test void prepareRejectsBadArgumentsWithoutCreatingReferenceOrDispatching() {
        AtomicInteger created = new AtomicInteger();
        try (var workers = DubboCallExecutorTest.executor(1);
             var references = cache((method, types, args) -> null, created)) {
            var invoker = invoker(workers, references);
            assertThatThrownBy(() -> invoker.prepare(context(target("echo", List.of("int")), "[\"secret\"]")))
                    .isInstanceOf(GatewayException.class);
            assertThat(created).hasValue(0);
        }
    }

    @Test void falseStartedGateNeverInvokesProvider() {
        AtomicInteger invoked = new AtomicInteger();
        try (var workers = DubboCallExecutorTest.executor(1);
             var references = cache((method, types, args) -> invoked.incrementAndGet(), new AtomicInteger())) {
            var call = invoker(workers, references).prepare(context(target("echo", List.of()), "[]"));
            var result = call.invoke(resolved(1234), timing(TIMEOUT), () -> false);
            assertThatThrownBy(result::join).isInstanceOf(java.util.concurrent.CancellationException.class);
            assertThat(invoked).hasValue(0);
        }
    }

    @Test @SuppressWarnings("unchecked") void retriesReceiveIndependentArgumentsAndTrustedContextIsCleared() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        try (var workers = DubboCallExecutorTest.executor(2);
             var references = cache((method, types, args) -> {
                 assertThat(Thread.currentThread().getName()).startsWith("argusgate-dubbo-");
                 assertThat(RpcContext.getClientAttachment().getAttachment("traceId")).isEqualTo("trace");
                 assertThat(RpcContext.getClientAttachment().getAttachment("apiKeyId")).isEqualTo("trusted-key");
                 assertThat(RpcContext.getClientAttachment().getAttachment("owner")).isEqualTo("trusted-owner");
                 assertThat(RpcContext.getClientAttachment().getAttachment("Authorization")).isNull();
                 Map<String, Object> value = (Map<String, Object>) args[0];
                 assertThat(value.get("value")).isEqualTo(1);
                 value.put("value", 99);
                 if (attempts.incrementAndGet() == 1) { throw new RpcException(RpcException.NETWORK_EXCEPTION, "private"); }
                 return value;
             }, new AtomicInteger())) {
            var context = context(target("echo", List.of("java.util.Map")), "[{\"value\":1}]");
            context.identity(new ApiKeyIdentity("trusted-key", "trusted-owner"));
            var call = invoker(workers, references).prepare(context);
            assertThatThrownBy(() -> call.invoke(resolved(1234), timing(TIMEOUT), () -> true).join())
                    .hasCauseInstanceOf(UpstreamCallException.class);
            assertThat(call.invoke(resolved(1234), timing(TIMEOUT), () -> true).get(3, TimeUnit.SECONDS).status()).isEqualTo(200);
            assertThat(workers.submit(TIMEOUT, () -> Map.copyOf(RpcContext.getClientAttachment().getObjectAttachments()))
                    .get(3, TimeUnit.SECONDS)).isEmpty();
        }
    }

    @Test void publicRequestDoesNotInheritIdentityFromPreviousPooledInvocation() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        try (var workers = DubboCallExecutorTest.executor(2);
             var references = cache((method, types, args) -> {
                 if (attempts.incrementAndGet() == 1) {
                     assertThat(RpcContext.getClientAttachment().getAttachment("owner")).isEqualTo("owner");
                 } else {
                     assertThat(RpcContext.getClientAttachment().getAttachment("owner")).isNull();
                     assertThat(RpcContext.getClientAttachment().getAttachment("apiKeyId")).isNull();
                 }
                 return null;
             }, new AtomicInteger())) {
            var invoker = invoker(workers, references);
            var authenticated = context(target("echo", List.of()), "[]");
            authenticated.identity(new ApiKeyIdentity("key", "owner"));
            invoker.prepare(authenticated).invoke(resolved(1234), timing(TIMEOUT), () -> true).get(3, TimeUnit.SECONDS);
            assertThat(invoker.prepare(context(target("echo", List.of()), "[]"))
                    .invoke(resolved(1234), timing(TIMEOUT), () -> true).get(3, TimeUnit.SECONDS).body())
                    .isEqualTo("null".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    @Test void queuedCancellationDoesNotClaimStarted() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicInteger started = new AtomicInteger();
        try (var workers = DubboCallExecutorTest.executor(1);
             var references = cache((method, types, args) -> null, new AtomicInteger())) {
            var blocker = workers.submit(TIMEOUT, () -> { entered.countDown(); release.await(); return 1; });
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            var result = invoker(workers, references).prepare(context(target("echo", List.of()), "[]"))
                    .invoke(resolved(1234), timing(TIMEOUT), () -> { started.incrementAndGet(); return true; });
            result.cancel(true);
            release.countDown();
            blocker.get(3, TimeUnit.SECONDS);
            assertThat(started).hasValue(0);
        } finally { release.countDown(); }
    }

    @Test void oversizedSerializedResponseIsGatewayLocalAndNotRetryable() {
        try (var workers = DubboCallExecutorTest.executor(1);
             var references = cache((method, types, args) -> "x".repeat(1024 * 1024 + 1), new AtomicInteger())) {
            var call = invoker(workers, references).prepare(context(target("echo", List.of()), "[]"));
            assertThatThrownBy(() -> call.invoke(resolved(1234), timing(TIMEOUT), () -> true).join())
                    .hasCauseInstanceOf(UpstreamCallException.class)
                    .satisfies(failure -> {
                        var safe = (UpstreamCallException) failure.getCause();
                        assertThat(safe.code()).isEqualTo(GatewayErrorCode.BAD_GATEWAY);
                        assertThat(safe.downstreamFailure()).isFalse();
                        assertThat(safe.retryable()).isFalse();
                    });
        }
    }

    @Test void clientSideConnectTimeoutIsRetryable() {
        RpcException failure = new RpcException(RpcException.NETWORK_EXCEPTION, "private",
                new RemotingException((org.apache.dubbo.remoting.Channel) null, "client-side timeout"));
        try (var workers = DubboCallExecutorTest.executor(1);
             var references = cache((method, types, args) -> { throw failure; }, new AtomicInteger())) {
            var call = invoker(workers, references).prepare(context(target("echo", List.of()), "[]"));
            assertThatThrownBy(() -> call.invoke(resolved(1234), timing(TIMEOUT), () -> true).join())
                    .hasCauseInstanceOf(UpstreamCallException.class)
                    .satisfies(thrown -> {
                        var safe = (UpstreamCallException) thrown.getCause();
                        assertThat(safe.code()).isEqualTo(GatewayErrorCode.BAD_GATEWAY);
                        assertThat(safe.downstreamFailure()).isTrue();
                        assertThat(safe.retryable()).isTrue();
                        assertThat(safe.kind()).isEqualTo(AttemptFailureKind.CONNECT_TIMEOUT);
                        assertThat(safe.getCause()).isNull();
                        assertThat(safe.getMessage()).doesNotContain("private");
                    });
        }
    }

    @Test void providerNetworkCodeWithoutTransportShapeRemainsNonRetryable() {
        RpcException failure = new RpcException(RpcException.NETWORK_EXCEPTION, "provider-secret",
                new ExecutionException(new RemotingException(
                        (org.apache.dubbo.remoting.Channel) null, "Fail to decode request")));
        try (var workers = DubboCallExecutorTest.executor(1);
             var references = cache((method, types, args) -> { throw failure; }, new AtomicInteger())) {
            var call = invoker(workers, references).prepare(context(target("echo", List.of()), "[]"));
            assertThatThrownBy(() -> call.invoke(resolved(1234), timing(TIMEOUT), () -> true).join())
                    .hasCauseInstanceOf(UpstreamCallException.class)
                    .satisfies(thrown -> {
                        var safe = (UpstreamCallException) thrown.getCause();
                        assertThat(safe.downstreamFailure()).isTrue();
                        assertThat(safe.retryable()).isFalse();
                        assertThat(safe.getCause()).isNull();
                        assertThat(safe.getMessage()).doesNotContain("provider-secret");
                    });
        }
    }

    @Test void fixedAttemptTimeoutReusesReferenceAcrossDifferentRemainingBudgets() throws Exception {
        AtomicInteger created = new AtomicInteger();
        try (var workers = DubboCallExecutorTest.executor(1);
             var references = cache((method, types, args) -> null, created)) {
            var call = invoker(workers, references).prepare(context(target("echo", List.of()), "[]"));
            call.invoke(resolved(1234), new AttemptTiming(TIMEOUT, TIMEOUT), () -> true)
                    .get(3, TimeUnit.SECONDS);
            call.invoke(resolved(1234), new AttemptTiming(TIMEOUT, TIMEOUT.minusMillis(700)), () -> true)
                    .get(3, TimeUnit.SECONDS);
            assertThat(created).hasValue(1);
        }
    }

    @Test void differentFixedAttemptTimeoutsCreateDifferentReferences() throws Exception {
        AtomicInteger created = new AtomicInteger();
        try (var workers = DubboCallExecutorTest.executor(1);
             var references = cache((method, types, args) -> null, created)) {
            var call = invoker(workers, references).prepare(context(target("echo", List.of()), "[]"));
            call.invoke(resolved(1234), new AttemptTiming(TIMEOUT, TIMEOUT), () -> true)
                    .get(3, TimeUnit.SECONDS);
            call.invoke(resolved(1234), new AttemptTiming(TIMEOUT.plusMillis(1), TIMEOUT.plusMillis(1)), () -> true)
                    .get(3, TimeUnit.SECONDS);
            assertThat(created).hasValue(2);
        }
    }

    @Test void oldSnapshotRequestUsesItsFixedVersionForReferenceAdmission() throws Exception {
        AtomicInteger created = new AtomicInteger();
        GenericService service = (method, types, args) -> "ok";
        try (var workers = DubboCallExecutorTest.executor(1);
             var references = new DubboReferenceCache(4, key -> {
                 created.incrementAndGet();
                 return new DubboReferenceCache.Reference() {
                     public GenericService service() { return service; }
                     public void close() { }
                 };
             })) {
            // The request context is fixed on snapshot version 1 while current validity is 2.
            references.validity(key -> new DubboReferenceCache.Validity.Target(false, false, 2));
            var call = invoker(workers, references).prepare(context(target("echo", List.of()), "[]"));
            assertThat(call.invoke(resolved(1234), timing(TIMEOUT), () -> true)
                    .get(3, TimeUnit.SECONDS).status()).isEqualTo(200);
            assertThat(created).hasValue(1);
        }
    }

    static AttemptTiming timing(Duration timeout) {
        return new AttemptTiming(timeout, timeout);
    }
    static DubboUpstreamInvoker invoker(DubboCallExecutor workers, DubboReferenceCache references) {
        var mapper = new ObjectMapper();
        return new DubboUpstreamInvoker(new DubboArgumentConverter(mapper), workers, references, mapper);
    }
    static DubboReferenceCache cache(GenericService service, AtomicInteger created) {
        return new DubboReferenceCache(16, key -> {
            created.incrementAndGet();
            return new DubboReferenceCache.Reference() {
                public GenericService service() { return service; }
                public void close() { }
            };
        });
    }
    static UpstreamTarget.Dubbo target(String method, List<String> types) {
        return new UpstreamTarget.Dubbo("demo", "com.example.Fixture", method, types, "", "", true);
    }
    static RequestContext context(UpstreamTarget.Dubbo target, String body) {
        Route route = new Route("dubbo", "/", Set.of("POST"), target, 0, AuthPolicy.NONE);
        var store = new GatewayConfigStore(new GatewayConfigCandidate(List.of(route), List.of()), Clock.systemUTC(),
                new GatewayConfigCapabilities(true, true, true), null);
        GatewayRequest request = DubboArgumentConverterTest.request(body);
        var context = new RequestContext(request, store.current());
        context.routeMatch(new RouteMatch(route, "/"));
        return context;
    }
    static ResolvedTarget resolved(int port) {
        ServiceDirectory directory = new ServiceDirectory();
        directory.replace("demo", List.of(new UpstreamInstance("demo", "one", "127.0.0.1", port,
                1, true, true, "dubbo")));
        var selection = directory.selectForAttempt("demo", Set.of(), java.time.Instant.now(), true,
                instance -> "dubbo".equals(instance.scheme())).orElseThrow();
        return new ResolvedTarget(null, selection.instance(), selection);
    }
}
