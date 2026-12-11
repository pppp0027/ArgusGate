package com.pppp.argusgate.center.version;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pppp.argusgate.center.api.ApiException;
import com.pppp.argusgate.center.config.CenterProperties;
import com.pppp.argusgate.model.config.GatewayConfigDocument;
import com.pppp.argusgate.model.config.GatewayConfigJsonCodec;
import com.pppp.argusgate.model.config.GatewayConfigValidationException;
import com.pppp.argusgate.model.config.GatewayConfigValidator;
import org.springframework.stereotype.Service;

/**
 * Shared parse, whole-configuration validation and canonicalization for every center entry point.
 * Capability gates are re-evaluated on each call so a changed center configuration rejects old drafts.
 */
@Service
public class ConfigurationValidationService {

    private static final Pattern JSON_PATH = Pattern.compile("\\$[A-Za-z0-9._\\[\\]-]*");

    private final GatewayConfigJsonCodec codec;
    private final CenterProperties properties;

    public ConfigurationValidationService(GatewayConfigJsonCodec codec, CenterProperties properties) {
        this.codec = codec;
        this.properties = properties;
    }

    public GatewayConfigDocument validate(String configurationJson) {
        try {
            var candidate = codec.parse(configurationJson);
            GatewayConfigValidator.validate(candidate, properties.toCapabilities());
            return GatewayConfigDocument.from(candidate, codec);
        } catch (GatewayConfigValidationException exception) {
            throw ApiException.validation(exception.field());
        } catch (IllegalArgumentException exception) {
            throw ApiException.validation(safeField(exception));
        }
    }

    public static String safeField(IllegalArgumentException exception) {
        if (exception instanceof GatewayConfigValidationException validation) {
            return validation.field();
        }
        String message = exception.getMessage();
        if (message != null) {
            Matcher matcher = JSON_PATH.matcher(message);
            if (matcher.find()) {
                return matcher.group();
            }
        }
        return "$";
    }
}
