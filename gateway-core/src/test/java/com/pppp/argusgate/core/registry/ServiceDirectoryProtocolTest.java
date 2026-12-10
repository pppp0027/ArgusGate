package com.pppp.argusgate.core.registry;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import com.pppp.argusgate.core.resilience.AttemptOutcome;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class ServiceDirectoryProtocolTest {
    @Test
    void protocolFiltersApplyToBothOrdinarySelectionAndRecoveryProbes() {
        Clock clock = Clock.systemUTC();
        ServiceDirectory directory = new ServiceDirectory(new InstanceHealthSettings(1,
                Duration.ofSeconds(1), Duration.ofSeconds(5)), clock);
        directory.replace("mixed", List.of(instance("http", "http"), instance("dubbo", "dubbo")));
        var rpc = directory.selectForAttempt("mixed", Set.of(), clock.instant(), true,
                instance -> "dubbo".equals(instance.scheme())).orElseThrow();
        directory.recordAttempt(rpc, AttemptOutcome.FAILURE);
        var http = directory.selectForAttempt("mixed", Set.of(), clock.instant(), true).orElseThrow();
        directory.recordAttempt(http, AttemptOutcome.FAILURE);
        var later = clock.instant().plusSeconds(2);
        var httpProbe = directory.selectForAttempt("mixed", Set.of(), later, true).orElseThrow();
        assertThat(httpProbe.instance().scheme()).isEqualTo("http");
        assertThat(httpProbe.probe()).isTrue();
        var rpcProbe = directory.selectForAttempt("mixed", Set.of(), later, true,
                instance -> "dubbo".equals(instance.scheme())).orElseThrow();
        assertThat(rpcProbe.instance().scheme()).isEqualTo("dubbo");
        assertThat(rpcProbe.probe()).isTrue();
        directory.releaseAttempt(httpProbe);
        directory.releaseAttempt(rpcProbe);
    }

    @Test
    void instanceSubscribersCoexistWithMetricsAndCanBeClosedIndependently() {
        ServiceDirectory directory = new ServiceDirectory();
        AtomicInteger metrics = new AtomicInteger();
        directory.observe(new ServiceDirectory.Observer() {
            public void instancesReplaced(String service, long lifecycle) { metrics.incrementAndGet(); }
        });
        AtomicInteger first = new AtomicInteger();
        AtomicInteger second = new AtomicInteger();
        var firstHandle = directory.onInstancesChanged(first::incrementAndGet);
        var secondHandle = directory.onInstancesChanged(second::incrementAndGet);
        directory.onInstancesChanged(() -> { throw new IllegalStateException("isolated"); });
        assertThat(first).hasValue(1);
        assertThat(second).hasValue(1);
        directory.replace("mixed", List.of(instance("dubbo", "dubbo")));
        assertThat(first).hasValue(2);
        assertThat(second).hasValue(2);
        assertThat(metrics).hasValue(1);
        firstHandle.close();
        firstHandle.close();
        directory.remove("mixed");
        assertThat(first).hasValue(2);
        assertThat(second).hasValue(3);
        secondHandle.close();
    }

    @Test
    void initialNotificationReadsTheExistingAuthoritativeDirectory() {
        ServiceDirectory directory = new ServiceDirectory();
        directory.replace("mixed", List.of(instance("dubbo", "dubbo")));
        AtomicInteger seen = new AtomicInteger();
        var handle = directory.onInstancesChanged(() -> seen.set(directory.instances("mixed").size()));
        assertThat(seen).hasValue(1);
        directory.remove("mixed");
        assertThat(seen).hasValue(0);
        handle.close();
    }

    private static UpstreamInstance instance(String id, String scheme) {
        return new UpstreamInstance("mixed", id, "127.0.0.1", 12345, 1, true, true, scheme);
    }
}
