package com.pppp.argusgate.core.invoker.dubbo;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pppp.argusgate.core.error.GatewayErrorCode;
import com.pppp.argusgate.core.invoker.AttemptTiming;
import com.pppp.argusgate.core.invoker.ResolvedTarget;
import com.pppp.argusgate.core.invoker.UpstreamCallException;
import com.pppp.argusgate.core.invoker.UpstreamInvoker;
import com.pppp.argusgate.core.request.GatewayResponse;
import com.pppp.argusgate.core.request.RequestContext;
import com.pppp.argusgate.core.resilience.AttemptFailureKind;
import com.pppp.argusgate.model.route.UpstreamTarget;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.service.GenericService;

/** Adapts validated gateway calls to trusted-context Dubbo RPC and bounded JSON responses. */
public final class DubboUpstreamInvoker implements UpstreamInvoker {
    private final DubboArgumentConverter converter;
    private final DubboCallExecutor executor;
    private final DubboReferenceCache references;
    private final ObjectMapper mapper;

    public DubboUpstreamInvoker(DubboArgumentConverter converter, DubboCallExecutor executor,
                                DubboReferenceCache references, ObjectMapper mapper) {
        this.converter = converter;
        this.executor = executor;
        this.references = references;
        this.mapper = mapper;
    }

    @Override public PreparedCall prepare(RequestContext context) {
        UpstreamTarget.Dubbo target = (UpstreamTarget.Dubbo) context.routeMatch().route().target();
        DubboArgumentConverter.Arguments arguments = converter.convert(context.request(), target.parameterTypes());
        long requestSnapshotVersion = context.snapshot().version();
        return new PreparedCall() {
            @Override public boolean retryAllowed() { return target.idempotent(); }
            @Override public CompletableFuture<GatewayResponse> invoke(ResolvedTarget resolved, AttemptTiming timing,
                                                                         BooleanSupplier started) {
                Duration attemptTimeout = timing.effectiveTimeout();
                long deadline = System.nanoTime() + attemptTimeout.toNanos();
                var dispatched = new java.util.concurrent.atomic.AtomicBoolean();
                var responded = new java.util.concurrent.atomic.AtomicBoolean();
                return executor.submit(attemptTimeout, () -> {
                    try {
                        if (resolved.instance() == null || !"dubbo".equals(resolved.instance().scheme())) {
                            throw DubboCallExecutor.unavailable();
                        }
                        Object value;
                        try (DubboReferenceCache.Lease lease = references.acquire(
                                DubboReferenceCache.Key.of(target, resolved.instance(), timing.attemptTimeout()),
                                requestSnapshotVersion)) {
                            GenericService service = lease.service();
                            Object[] attemptArguments = arguments.copy();
                            clearContext();
                            RpcContext.getClientAttachment().setAttachment("traceId", context.traceId());
                            if (context.identity() != null) {
                                RpcContext.getClientAttachment().setAttachment("apiKeyId", context.identity().keyId());
                                RpcContext.getClientAttachment().setAttachment("owner", context.identity().owner());
                            }
                            if (Thread.currentThread().isInterrupted()) { throw new CancellationException(); }
                            if (System.nanoTime() >= deadline) { throw DubboCallExecutor.timeout(false); }
                            if (!started.getAsBoolean()) { throw new CancellationException(); }
                            dispatched.set(true);
                            value = service.$invoke(target.method(), target.parameterTypes().toArray(String[]::new),
                                    attemptArguments);
                            responded.set(true);
                        }
                        BoundedJson output = new BoundedJson();
                        try {
                            mapper.writeValue(output, value);
                        } catch (IOException | RuntimeException serialization) {
                            throw gatewayFailure();
                        }
                        if (System.nanoTime() >= deadline) { throw gatewayTimeout(); }
                        return new GatewayResponse(200, Map.of("Content-Type", List.of("application/json")), output.bytes());
                    } catch (CancellationException | UpstreamCallException failure) {
                        throw failure;
                    } catch (InterruptedException failure) {
                        Thread.currentThread().interrupt();
                        throw new CancellationException();
                    } catch (Throwable failure) {
                        throw mapFailure(failure);
                    } finally { clearContext(); }
                }, dispatched::get, responded::get);
            }
        };
    }

    /**
     * Dubbo marks provider-side rejections (missing interface, method or signature) with the same
     * network code it uses for real transport failures, so retry eligibility additionally requires
     * a transport cause such as java.io/java.net/Netty or the cause-less client connect-timeout
     * shape; provider payload text is never inspected.
     */
    private static UpstreamCallException mapFailure(Throwable failure) {
        if (failure instanceof RpcException rpc) {
            if (rpc.isTimeout()) { return DubboCallExecutor.timeout(); }
            if (rpc.isNetwork()) {
                if (clientConnectTimeout(rpc)) {
                    return new UpstreamCallException(GatewayErrorCode.BAD_GATEWAY, true, true,
                            AttemptFailureKind.CONNECT_TIMEOUT);
                }
                if (transportFailure(failure)) {
                    return new UpstreamCallException(GatewayErrorCode.BAD_GATEWAY, true, true,
                            AttemptFailureKind.CONNECT_FAILURE);
                }
            }
        }
        return new UpstreamCallException(GatewayErrorCode.BAD_GATEWAY, true, false, AttemptFailureKind.INTERNAL);
    }

    /**
     * A firewalled provider that drops connection SYNs makes NettyClient throw a cause-less
     * RemotingException, which DubboInvoker wraps as the direct cause of the RpcException.
     * Provider-side signature errors arrive through an ExecutionException wrapper instead, so no
     * provider payload text is inspected.
     */
    private static boolean clientConnectTimeout(RpcException failure) {
        Throwable cause = failure.getCause();
        return cause instanceof org.apache.dubbo.remoting.RemotingException && cause.getCause() == null;
    }

    private static boolean transportFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.io.IOException) { return true; }
            String type = cause.getClass().getName();
            if (type.startsWith("io.netty.channel.") || type.startsWith("java.nio.channels.")) { return true; }
        }
        return false;
    }

    /** The provider returned successfully; the gateway could not render the result within its limits. */
    private static UpstreamCallException gatewayFailure() {
        return new UpstreamCallException(GatewayErrorCode.BAD_GATEWAY, false, false, AttemptFailureKind.INTERNAL);
    }

    /** The RPC completed but response rendering crossed the attempt deadline. */
    private static UpstreamCallException gatewayTimeout() {
        return new UpstreamCallException(GatewayErrorCode.GATEWAY_TIMEOUT, false, false,
                AttemptFailureKind.RESPONSE_TIMEOUT);
    }

    private static void clearContext() {
        RpcContext.removeClientAttachment();
        RpcContext.removeServerAttachment();
        RpcContext.removeClientResponseContext();
        RpcContext.removeServerResponseContext();
        RpcContext.removeServiceContext();
        RpcContext.removeCancellationContext();
        RpcContext.removeContext();
    }

    /** Checks each write before allocation; the byte buffer can never grow beyond the response cap. */
    private static final class BoundedJson extends OutputStream {
        private static final int MAXIMUM = 1024 * 1024;
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream(8192);
        private int count;
        @Override public void write(int value) throws IOException {
            reserve(1);
            bytes.write(value);
        }
        @Override public void write(byte[] value, int offset, int length) throws IOException {
            reserve(length);
            bytes.write(value, offset, length);
        }
        private void reserve(int length) throws IOException {
            if (length > MAXIMUM - count) { throw new IOException("Dubbo response exceeds size limit"); }
            count += length;
        }
        byte[] bytes() { return bytes.toByteArray(); }
    }
}
