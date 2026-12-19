package com.pppp.argusgate.core.management;

import java.math.BigInteger;
import java.time.Instant;
import java.util.concurrent.TimeUnit;

import com.pppp.argusgate.core.config.GatewayConfigSnapshot;
import com.pppp.argusgate.core.llm.quota.TokenQuota;
import com.pppp.argusgate.model.auth.ApiKeyIdentity;
import com.pppp.argusgate.model.route.LlmModel;
import com.pppp.argusgate.model.route.Route;
import com.pppp.argusgate.model.route.UpstreamTarget;

/**
 * Read-only, redacted daily LLM token-quota snapshot for one route, logical model and key hash.
 * Raw API keys, keyId and owner are never returned.
 */
public record ConsoleLlmQuotaSnapshot(
        String routeId,
        String model,
        String dimension,
        String keyHash,
        boolean present,
        long limit,
        String used,
        String reserved,
        String remaining,
        String costMicrounits,
        Instant windowStart,
        Instant windowEnd) {

    static final long READ_TIMEOUT_MILLIS = 3000;

    static LlmModel findModel(GatewayConfigSnapshot snapshot, String routeId, String modelName) {
        for (Route route : snapshot.routes().routes()) {
            if (!route.routeId().equals(routeId)) {
                continue;
            }
            if (!(route.target() instanceof UpstreamTarget.Llm llm)) {
                return null;
            }
            for (LlmModel model : llm.models()) {
                if (model.name().equals(modelName)) {
                    return model;
                }
            }
            return null;
        }
        return null;
    }

    static ConsoleLlmQuotaSnapshot read(GatewayConfigSnapshot snapshot, TokenQuota quota,
                                        String routeId, String modelName, String keyHash,
                                        LlmModel model, ApiKeyIdentity identity) throws Exception {
        LlmModel.Quota policy = model.quota();
        String dimension = policy.dimension().name();
        String scopeIdentity = policy.dimension() == LlmModel.Dimension.OWNER
                ? identity.owner() : identity.keyId();
        TokenQuota.QuotaSnapshot raw = quota.read(routeId, modelName, dimension, scopeIdentity)
                .get(READ_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
        return from(routeId, modelName, dimension, keyHash, policy.tokenLimit(), raw);
    }

    static ConsoleLlmQuotaSnapshot from(String routeId, String modelName, String dimension,
                                        String keyHash, long configuredLimit,
                                        TokenQuota.QuotaSnapshot raw) {
        BigInteger limit = BigInteger.valueOf(configuredLimit);
        BigInteger remaining = limit.subtract(raw.used()).subtract(raw.reserved());
        if (remaining.signum() < 0) {
            remaining = BigInteger.ZERO;
        }
        return new ConsoleLlmQuotaSnapshot(
                routeId,
                modelName,
                dimension,
                keyHash,
                raw.present(),
                configuredLimit,
                raw.used().toString(),
                raw.reserved().toString(),
                remaining.toString(),
                raw.costMicrounits().toString(),
                raw.windowStart(),
                raw.windowEnd());
    }
}
