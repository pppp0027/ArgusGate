package com.pppp.argusgate.center.version;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.pppp.argusgate.center.api.ApiException;
import org.springframework.stereotype.Service;

@Service
public class ConsoleConfiguration {

    public record Preview(JsonNode configuration, List<String> changedKeyIds) {
    }

    private final ObjectReader reader;
    private final VersionService versions;
    private final ConfigurationValidationService validation;

    public ConsoleConfiguration(ObjectMapper mapper, VersionService versions,
                                ConfigurationValidationService validation) {
        this.reader = mapper.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
        this.versions = versions;
        this.validation = validation;
    }

    public Preview preview(UUID version, UUID compareTo) {
        return redact(versions.requireVersion(version).content(), compareTo);
    }

    public Preview validate(String configuration, UUID base, UUID compareTo) {
        String content = restoreHashes(configuration, base);
        return redact(validation.validate(content).content(), compareTo);
    }

    private Preview redact(String content, UUID compareTo) {
        JsonNode config = read(content);
        Map<String, String> previous = hashes(compareTo);
        List<String> changed = new ArrayList<>();
        for (JsonNode node : config.path("api-keys")) {
            ObjectNode key = (ObjectNode) node;
            String id = key.path("key-id").textValue();
            JsonNode hash = key.remove("key-hash");
            if (previous.containsKey(id) && !previous.get(id).equals(hash.textValue())) {
                changed.add(id);
            }
        }
        return new Preview(config, changed);
    }

    /** Only an omitted field inherits the immutable base value. Explicit nulls must fail validation. */
    public String restoreHashes(String configuration, UUID base) {
        if (base == null) {
            return configuration;
        }
        JsonNode config = read(configuration);
        Map<String, String> previous = hashes(base);
        for (JsonNode node : config.path("api-keys")) {
            String id = node.path("key-id").textValue();
            if (node instanceof ObjectNode key && !key.has("key-hash") && previous.containsKey(id)) {
                key.put("key-hash", previous.get(id));
            }
        }
        return config.toString();
    }

    private Map<String, String> hashes(UUID version) {
        Map<String, String> result = new HashMap<>();
        if (version != null) {
            for (JsonNode key : read(versions.requireVersion(version).content()).path("api-keys")) {
                result.put(key.path("key-id").textValue(), key.path("key-hash").textValue());
            }
        }
        return result;
    }

    private JsonNode read(String json) {
        try {
            return reader.readTree(json);
        } catch (JsonProcessingException exception) {
            throw ApiException.validation("$");
        }
    }
}
