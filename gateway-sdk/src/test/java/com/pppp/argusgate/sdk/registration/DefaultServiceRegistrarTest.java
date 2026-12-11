package com.pppp.argusgate.sdk.registration;

import com.pppp.argusgate.sdk.annotation.ArgusGateProtocol;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ExtendWith(OutputCaptureExtension.class)
class DefaultServiceRegistrarTest {
    private static final String SECRET = "password=DO-NOT-LOG-THIS";

    @Test
    void groupsPortsSortsOperationsAndClosesOnceInReverseOrder() {
        RecordingClient client = new RecordingClient();
        AtomicInteger factories = new AtomicInteger();
        DefaultServiceRegistrar registrar = new DefaultServiceRegistrar(() -> {
            factories.incrementAndGet();
            return client;
        }, true);
        List<ServiceEndpoint> endpoints = List.of(endpoint("b", 81), endpoint("a", 82), endpoint("a", 80));
        registrar.register(endpoints);
        registrar.register(endpoints);
        assertThat(registrar.state()).isEqualTo(DefaultServiceRegistrar.State.REGISTERED);
        registrar.close();
        registrar.close();
        registrar.register(endpoints);
        assertThat(factories).hasValue(1);
        assertThat(client.events).containsExactly("register:a:80,82", "register:b:81",
                "deregister:b:81", "deregister:a:80,82", "close");
        assertThat(registrar.state()).isEqualTo(DefaultServiceRegistrar.State.CLOSED);
    }

    @Test
    void failFastCleansUncertainBatchBeforePreviousSuccessAndSanitizes(CapturedOutput output) {
        RecordingClient client = new RecordingClient();
        client.failingService = "c";
        client.failCleanup = true;
        client.failClose = true;
        DefaultServiceRegistrar registrar = new DefaultServiceRegistrar(() -> client, true);
        assertThatThrownBy(() -> registrar.register(List.of(endpoint("d", 80), endpoint("b", 80),
                endpoint("a", 80), endpoint("c", 80))))
                .isInstanceOf(IllegalStateException.class).hasNoCause()
                .hasMessage("ArgusGate SDK registration failed; cleanup attempted");
        registrar.close();
        assertThat(client.events).containsExactly("register:a:80", "register:b:80", "register:c:80",
                "deregister:c:80", "deregister:b:80", "deregister:a:80", "close");
        assertThat(output.getAll()).doesNotContain(SECRET, "DO-NOT-LOG-THIS");
    }

    @Test
    void bestEffortPreservesSuccessAndDoesNotRetryFailedCleanup() {
        RecordingClient client = new RecordingClient();
        client.failingService = "b";
        client.failCleanup = true;
        DefaultServiceRegistrar registrar = new DefaultServiceRegistrar(() -> client, false);
        registrar.register(List.of(endpoint("a", 80), endpoint("b", 80), endpoint("c", 80)));
        assertThat(registrar.state()).isEqualTo(DefaultServiceRegistrar.State.PARTIAL);
        registrar.close();
        assertThat(client.events).containsExactly("register:a:80", "register:b:80", "deregister:b:80",
                "register:c:80", "deregister:c:80", "deregister:a:80", "close");
    }

    @Test
    void allFailuresCloseClientWithoutFailingBestEffortStartup() {
        RecordingClient client = new RecordingClient();
        client.failingService = "a";
        DefaultServiceRegistrar registrar = new DefaultServiceRegistrar(() -> client, false);
        registrar.register(List.of(endpoint("a", 80), endpoint("a", 81)));
        registrar.close();
        assertThat(client.events).containsExactly("register:a:80,81", "deregister:a:80,81", "close");
        assertThat(registrar.state()).isEqualTo(DefaultServiceRegistrar.State.CLOSED);
    }

    @Test
    void creationFailureIsSafeAndBestEffortDoesNotRetry(CapturedOutput output) {
        AtomicInteger attempts = new AtomicInteger();
        RegistrationClientFactory factory = () -> {
            attempts.incrementAndGet();
            throw new IllegalStateException(SECRET);
        };
        DefaultServiceRegistrar bestEffort = new DefaultServiceRegistrar(factory, false);
        bestEffort.register(List.of(endpoint("a", 80)));
        bestEffort.register(List.of(endpoint("a", 80)));
        bestEffort.close();
        assertThat(attempts).hasValue(1);
        DefaultServiceRegistrar failFast = new DefaultServiceRegistrar(factory, true);
        assertThatThrownBy(() -> failFast.register(List.of(endpoint("a", 80))))
                .isInstanceOf(IllegalStateException.class).hasNoCause().hasMessageNotContaining(SECRET);
        failFast.close();
        assertThat(output.getAll()).doesNotContain("DO-NOT-LOG-THIS");
    }

    @Test
    void closingBeforeReadyPreventsClientCreation() {
        AtomicInteger attempts = new AtomicInteger();
        DefaultServiceRegistrar registrar = new DefaultServiceRegistrar(() -> {
            attempts.incrementAndGet();
            return new RecordingClient();
        }, true);
        registrar.close();
        registrar.register(List.of(endpoint("a", 80)));
        assertThat(attempts).hasValue(0);
    }

    @Test
    void closeDuringCreationWaitsForLateClientWithoutStartingRegistration() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        RecordingClient client = new RecordingClient();
        DefaultServiceRegistrar registrar = new DefaultServiceRegistrar(() -> {
            entered.countDown();
            await(release);
            return client;
        }, true);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> registration = executor.submit(() -> registrar.register(List.of(endpoint("a", 80))));
            await(entered);
            // A separate thread must acquire the registrar lock while the external call is blocked.
            assertThat(executor.submit(registrar::state).get(5, TimeUnit.SECONDS))
                    .isEqualTo(DefaultServiceRegistrar.State.REGISTERING);
            CompletableFuture<Void> first = registrar.closeAsync().toCompletableFuture();
            CompletableFuture<Void> second = registrar.closeAsync().toCompletableFuture();
            assertThat(first).isNotDone();
            assertThat(second).isNotDone();
            release.countDown();
            registration.get(5, TimeUnit.SECONDS);
            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);
            assertThat(client.events).containsExactly("close");
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void closeDuringRegistrationCleansLateSuccessAndRejectsFurtherAttempts() throws Exception {
        concurrentClose(false);
    }

    @Test
    void closeRacingFailFastRollbackHasOneCleanupOwner() throws Exception {
        concurrentClose(true);
    }

    private void concurrentClose(boolean fail) throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        RecordingClient client = new RecordingClient() {
            @Override
            public void register(List<ServiceEndpoint> endpoints) {
                super.register(endpoints);
                if (endpoints.get(0).service().equals("b")) {
                    entered.countDown();
                    await(release);
                    if (fail) {
                        throw new IllegalStateException(SECRET);
                    }
                }
            }
        };
        DefaultServiceRegistrar registrar = new DefaultServiceRegistrar(() -> client, true);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> registration = executor.submit(() -> {
                try {
                    registrar.register(List.of(endpoint("a", 80), endpoint("b", 80), endpoint("c", 80)));
                    assertThat(fail).isFalse();
                } catch (IllegalStateException exception) {
                    assertThat(fail).isTrue();
                    assertThat(exception).hasNoCause().hasMessageNotContaining(SECRET);
                }
            });
            await(entered);
            registrar.register(List.of(endpoint("d", 80)));
            CompletableFuture<Void> closed = registrar.closeAsync().toCompletableFuture();
            assertThat(closed).isNotDone();
            assertThat(registrar.state()).isEqualTo(DefaultServiceRegistrar.State.CLOSING);
            CountDownLatch syncStopEntered = new CountDownLatch(1);
            Future<?> synchronousStop = executor.submit(() -> {
                syncStopEntered.countDown();
                registrar.close();
            });
            await(syncStopEntered);
            assertThat(synchronousStop.isDone()).isFalse();
            release.countDown();
            registration.get(5, TimeUnit.SECONDS);
            synchronousStop.get(5, TimeUnit.SECONDS);
            closed.get(5, TimeUnit.SECONDS);
            registrar.close();
            assertThat(client.events).containsExactly("register:a:80", "register:b:80",
                    "deregister:b:80", "deregister:a:80", "close");
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void cleanupAndClientCloseRunOutsideLockAndCloseCompletionFollowsBoth() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch closing = new CountDownLatch(1);
        CountDownLatch closeRelease = new CountDownLatch(1);
        RecordingClient client = new RecordingClient() {
            @Override
            public void deregister(List<ServiceEndpoint> endpoints) {
                entered.countDown();
                await(release);
                super.deregister(endpoints);
            }
            @Override
            public void close() {
                closing.countDown();
                await(closeRelease);
                super.close();
            }
        };
        DefaultServiceRegistrar registrar = new DefaultServiceRegistrar(() -> client, true);
        registrar.register(List.of(endpoint("a", 80)));
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> shutdown = executor.submit(registrar::close);
            await(entered);
            assertThat(executor.submit(registrar::state).get(5, TimeUnit.SECONDS))
                    .isEqualTo(DefaultServiceRegistrar.State.CLOSING);
            CompletableFuture<Void> completion = registrar.closeAsync().toCompletableFuture();
            release.countDown();
            await(closing);
            assertThat(executor.submit(registrar::state).get(5, TimeUnit.SECONDS))
                    .isEqualTo(DefaultServiceRegistrar.State.CLOSING);
            assertThat(completion).isNotDone();
            closeRelease.countDown();
            shutdown.get(5, TimeUnit.SECONDS);
            completion.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            closeRelease.countDown();
            executor.shutdownNow();
        }
    }

    static ServiceEndpoint endpoint(String service, int port) {
        return new ServiceEndpoint(service, ArgusGateProtocol.DUBBO, "DEFAULT_GROUP", "127.0.0.1", port,
                1.0, Map.of("scheme", "dubbo", "argusgate.sdk.version", "1"));
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("Timed out waiting for controlled test interleaving");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }

    private static class RecordingClient implements RegistrationClient {
        final List<String> events = new ArrayList<>();
        String failingService;
        boolean failCleanup;
        boolean failClose;

        @Override
        public void register(List<ServiceEndpoint> endpoints) {
            events.add("register:" + identity(endpoints));
            if (endpoints.get(0).service().equals(failingService)) {
                throw new IllegalStateException(SECRET);
            }
        }
        @Override
        public void deregister(List<ServiceEndpoint> endpoints) {
            events.add("deregister:" + identity(endpoints));
            if (failCleanup) {
                throw new IllegalStateException(SECRET);
            }
        }
        @Override
        public void close() {
            events.add("close");
            if (failClose) {
                throw new IllegalStateException(SECRET);
            }
        }
        private String identity(List<ServiceEndpoint> endpoints) {
            return endpoints.get(0).service() + ":" + String.join(",", endpoints.stream()
                    .map(endpoint -> Integer.toString(endpoint.port())).toList());
        }
    }
}
