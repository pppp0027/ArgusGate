package com.pppp.argusgate.center.api;

import java.io.IOException;
import java.io.StringWriter;
import java.util.HashSet;
import java.util.Set;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonToken;
import org.springframework.stereotype.Component;

/**
 * Strict streaming parser for admin request envelopes. Duplicate and unknown fields are rejected
 * before any binding can silently overwrite them; the configuration object is captured as raw
 * JSON and handed to the shared strict codec.
 */
@Component
public class AdminRequestParser {

    private final JsonFactory factory = JsonFactory.builder().build();

    public record CreateDraftCommand(String changeReason, String configurationJson) {
    }

    public record ValidateDraftCommand(String configurationJson) {
    }

    public record PublishCommand(long expectedRevision, String changeReason) {
    }

    public record ImportCommand(String changeReason) {
    }

    public CreateDraftCommand createDraft(byte[] body) {
        return draft(body, true);
    }

    public ValidateDraftCommand validateDraft(byte[] body) {
        return new ValidateDraftCommand(draft(body, false).configurationJson());
    }

    private CreateDraftCommand draft(byte[] body, boolean requireReason) {
        try (JsonParser parser = factory.createParser(body)) {
            Set<String> seen = new HashSet<>();
            String reason = null;
            String configuration = null;
            boolean hasReason = false;
            boolean hasConfiguration = false;
            requireStart(parser);
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                String field = field(seen, parser);
                parser.nextToken();
                switch (field) {
                    case "changeReason" -> {
                        requireString(parser, "$.changeReason");
                        reason = parser.getText();
                        hasReason = true;
                    }
                    case "configuration" -> {
                        if (parser.currentToken() != JsonToken.START_OBJECT) {
                            throw ApiException.badRequest("$.configuration");
                        }
                        configuration = copy(parser);
                        hasConfiguration = true;
                    }
                    default -> throw ApiException.badRequest("$");
                }
            }
            requireEnd(parser);
            if ((requireReason && !hasReason) || !hasConfiguration) {
                throw ApiException.badRequest("$");
            }
            return new CreateDraftCommand(reason, configuration);
        } catch (JsonProcessingException exception) {
            throw ApiException.badRequest("$");
        } catch (IOException exception) {
            throw ApiException.badRequest("$");
        }
    }

    public PublishCommand publish(byte[] body) {
        try (JsonParser parser = factory.createParser(body)) {
            Set<String> seen = new HashSet<>();
            Long revision = null;
            String reason = null;
            requireStart(parser);
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                String field = field(seen, parser);
                parser.nextToken();
                switch (field) {
                    case "expectedRevision" -> {
                        if (parser.currentToken() != JsonToken.VALUE_NUMBER_INT) {
                            throw ApiException.badRequest("$.expectedRevision");
                        }
                        revision = parser.getLongValue();
                        if (revision < 0) {
                            throw ApiException.badRequest("$.expectedRevision");
                        }
                    }
                    case "changeReason" -> {
                        requireString(parser, "$.changeReason");
                        reason = parser.getText();
                    }
                    default -> throw ApiException.badRequest("$");
                }
            }
            requireEnd(parser);
            if (revision == null || reason == null) {
                throw ApiException.badRequest("$");
            }
            return new PublishCommand(revision, reason);
        } catch (JsonProcessingException exception) {
            throw ApiException.badRequest("$");
        } catch (IOException exception) {
            throw ApiException.badRequest("$");
        }
    }

    public ImportCommand importCurrent(byte[] body) {
        try (JsonParser parser = factory.createParser(body)) {
            Set<String> seen = new HashSet<>();
            String reason = null;
            requireStart(parser);
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                String field = field(seen, parser);
                parser.nextToken();
                if (!"changeReason".equals(field)) {
                    throw ApiException.badRequest("$");
                }
                requireString(parser, "$.changeReason");
                reason = parser.getText();
            }
            requireEnd(parser);
            if (reason == null) {
                throw ApiException.badRequest("$");
            }
            return new ImportCommand(reason);
        } catch (JsonProcessingException exception) {
            throw ApiException.badRequest("$");
        } catch (IOException exception) {
            throw ApiException.badRequest("$");
        }
    }

    private static void requireStart(JsonParser parser) throws IOException {
        if (parser.nextToken() != JsonToken.START_OBJECT) {
            throw ApiException.badRequest("$");
        }
    }

    private static void requireEnd(JsonParser parser) throws IOException {
        if (parser.currentToken() != JsonToken.END_OBJECT || parser.nextToken() != null) {
            throw ApiException.badRequest("$");
        }
    }

    private static String field(Set<String> seen, JsonParser parser) throws IOException {
        String name = parser.currentName();
        if (name == null || !seen.add(name)) {
            throw ApiException.badRequest("$");
        }
        return name;
    }

    private static void requireString(JsonParser parser, String field) throws IOException {
        if (parser.currentToken() != JsonToken.VALUE_STRING) {
            throw ApiException.badRequest(field);
        }
    }

    private String copy(JsonParser parser) throws IOException {
        StringWriter writer = new StringWriter();
        try (JsonGenerator generator = factory.createGenerator(writer)) {
            generator.copyCurrentStructure(parser);
        }
        return writer.toString();
    }
}
