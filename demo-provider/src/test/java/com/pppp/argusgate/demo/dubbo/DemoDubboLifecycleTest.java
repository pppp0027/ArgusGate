package com.pppp.argusgate.demo.dubbo;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DemoDubboLifecycleTest {

    private final DemoDubboServiceExport service = mock(DemoDubboServiceExport.class);
    private final DemoDubboLifecycle lifecycle = new DemoDubboLifecycle(service);

    @Test
    void exportsOnceAndClosesOnceWithoutRestarting() {
        when(service.export()).thenReturn(23456);
        lifecycle.start();
        lifecycle.start();
        assertThat(lifecycle.isRunning()).isTrue();
        assertThat(lifecycle.getPhase()).isZero();
        lifecycle.stop();
        lifecycle.destroy();
        lifecycle.start();
        assertThat(lifecycle.isRunning()).isFalse();
        var order = inOrder(service);
        order.verify(service).export();
        order.verify(service).close();
        order.verifyNoMoreInteractions();
    }

    @Test
    void exportFailureCleansPartialResourcesWithoutLeakingExceptionText() {
        when(service.export()).thenThrow(new IllegalStateException("unsafe export details"));
        assertThatIllegalStateException().isThrownBy(lifecycle::start)
                .withMessage("Demo Dubbo startup failed; resources released").withNoCause();
        assertThat(lifecycle.isRunning()).isFalse();
        lifecycle.stop();
        lifecycle.start();
        verify(service).export();
        verify(service).close();
    }

    @Test
    void cleanupFailureIsIsolatedAndRepeatedCloseDoesNotRetry() {
        when(service.export()).thenReturn(23456);
        lifecycle.start();
        doThrow(new IllegalStateException("unsafe export details")).when(service).close();
        assertThatCode(lifecycle::stop).doesNotThrowAnyException();
        lifecycle.destroy();
        verify(service).close();
        assertThat(lifecycle.isRunning()).isFalse();
    }

    @Test
    void closeBeforeStartNeverExports() {
        lifecycle.stop();
        lifecycle.start();
        verify(service, never()).export();
        verify(service).close();
    }
}
