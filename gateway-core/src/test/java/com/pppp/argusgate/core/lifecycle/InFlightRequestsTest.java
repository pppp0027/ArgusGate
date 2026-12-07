package com.pppp.argusgate.core.lifecycle;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class InFlightRequestsTest {

    private final InFlightRequests inFlight = new InFlightRequests();

    @Test
    void shutdownRejectsNewEntriesButKeepsExistingRegistrations() {
        InFlightRequests.Registration registration = inFlight.tryEnter();
        assertThat(registration).isNotNull();

        inFlight.beginShutdown();

        assertThat(inFlight.tryEnter()).isNull();
        assertThat(inFlight.size()).isEqualTo(1);
        registration.close();
        assertThat(inFlight.size()).isZero();
    }

    @Test
    void boundedDrainReturnsWhenTheLastRegistrationCloses() throws Exception {
        InFlightRequests.Registration registration = inFlight.tryEnter();
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Boolean> drained = new AtomicReference<>();
        Thread waiter = new Thread(() -> {
            drained.set(inFlight.awaitZero(Duration.ofSeconds(5)));
            done.countDown();
        });
        waiter.start();

        assertThat(done.await(200, TimeUnit.MILLISECONDS)).isFalse();
        registration.close();
        assertThat(done.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(drained.get()).isTrue();
    }

    @Test
    void timeoutIsBoundedAndForceCancelReachesAttachedFutures() {
        InFlightRequests.Registration registration = inFlight.tryEnter();
        CompletableFuture<String> output = new CompletableFuture<>();
        registration.attach(output);

        long started = System.nanoTime();
        assertThat(inFlight.awaitZero(Duration.ofMillis(100))).isFalse();
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThanOrEqualTo(Duration.ofMillis(50));

        inFlight.cancelAll();
        assertThat(output).isCancelled();
        registration.close();
        assertThat(inFlight.awaitZero(Duration.ofMillis(100))).isTrue();
    }

    @Test
    void closeIsIdempotentAndCancelRequestedBeforeAttachStillCancels() {
        InFlightRequests.Registration registration = inFlight.tryEnter();
        registration.close();
        registration.close();
        assertThat(inFlight.size()).isZero();

        InFlightRequests fresh = new InFlightRequests();
        InFlightRequests.Registration second = fresh.tryEnter();
        second.cancel();
        CompletableFuture<String> output = new CompletableFuture<>();
        second.attach(output);
        assertThat(output).isCancelled();
        second.close();
        assertThat(fresh.size()).isZero();
    }
}
