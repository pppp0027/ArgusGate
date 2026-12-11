package com.pppp.argusgate.center.publication;

import com.pppp.argusgate.center.api.ApiException;
import com.pppp.argusgate.center.version.ConfigVersion;
import com.pppp.argusgate.center.version.ConfigVersionSummary;
import com.pppp.argusgate.center.version.ConfigurationValidationService;
import com.pppp.argusgate.model.config.GatewayConfigDocument;
import org.springframework.stereotype.Component;

/**
 * Classifies a server-read remote value against the target version and the latest confirmed
 * baseline. Only the current confirmed baseline may authorize a conditional write; arbitrary
 * historical versions never widen the overwrite allowance.
 */
@Component
public class RemoteContentClassifier {

    public enum Kind {
        /** The remote canonical content already equals the task target. */
        TARGET,
        /** The remote canonical content equals the latest confirmed baseline. */
        BASELINE,
        /** No confirmed baseline exists and the server has no content. */
        FIRST_CREATE,
        /** The remote content cannot be adopted without an explicit import. */
        CONFLICT
    }

    public record Result(Kind kind, RemoteConfig remote, String conflictCode) {
    }

    private final ConfigurationValidationService validation;

    public RemoteContentClassifier(ConfigurationValidationService validation) {
        this.validation = validation;
    }

    public Result classify(RemoteConfig remote, ConfigVersion target, ConfigVersionSummary confirmed) {
        if (remote.emptyContent()) {
            if (confirmed == null) {
                return new Result(Kind.FIRST_CREATE, remote, null);
            }
            return new Result(Kind.CONFLICT, remote, "REMOTE_CONFIGURATION_REMOVED");
        }
        GatewayConfigDocument document;
        try {
            document = validation.validate(remote.content());
        } catch (ApiException exception) {
            return new Result(Kind.CONFLICT, remote, "REMOTE_CONFIGURATION_INVALID");
        }
        if (document.contentSha256().equals(target.contentSha256())) {
            return new Result(Kind.TARGET, remote, null);
        }
        if (confirmed != null && document.contentSha256().equals(confirmed.contentSha256())) {
            return new Result(Kind.BASELINE, remote, null);
        }
        return new Result(Kind.CONFLICT, remote, "REMOTE_DRIFT");
    }
}
