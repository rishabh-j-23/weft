package dev.weft.common;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.weft.workflow.WorkflowDefinition;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * One place that owns JSON conversion. The "strict" mapper rejects unknown workflow
 * fields so typos in a workflow definition surface at registration time, not at 2am
 * when the step finally runs.
 */
public class JsonCodec {

    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
    };

    private final ObjectMapper mapper;
    private final ObjectMapper strict;

    public JsonCodec(ObjectMapper mapper) {
        this.mapper = mapper;
        this.strict = mapper.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }

    public String write(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unable to serialise JSON", e);
        }
    }

    public Map<String, Object> readMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return mapper.readValue(json, MAP);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unable to parse JSON object", e);
        }
    }

    public Map<String, Object> convertMap(Object value) {
        return mapper.convertValue(value, MAP);
    }

    /**
     * Converts a JSON-compatible value (map/list/scalar) into a typed Java object such
     * as a record. Used by tool steps to read run input and upstream step outputs.
     */
    public <T> T convert(Object value, Class<T> type) {
        if (value == null) {
            return null;
        }
        try {
            return mapper.convertValue(value, type);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Unable to convert value to " + type.getSimpleName() + ": "
                    + rootMessage(e), e);
        }
    }

    /**
     * Normalises an arbitrary tool return value (record, POJO, map, list, scalar) into
     * plain JSON-compatible values (Map/List/String/Number/Boolean) so it can be stored
     * in JSONB and read back by expressions. Null/void results become an empty object.
     */
    public Object normalize(Object value) {
        if (value == null) {
            return Map.of();
        }
        if (value instanceof String || value instanceof Number || value instanceof Boolean) {
            return value;
        }
        try {
            Object converted = mapper.convertValue(value, Object.class);
            return converted == null ? Map.of() : converted;
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Value is not JSON-serialisable: " + rootMessage(e), e);
        }
    }

    public Optional<Object> tryParseJson(String text) {
        if (text == null) {
            return Optional.empty();
        }
        String trimmed = text.trim();
        if (!(trimmed.startsWith("{") || trimmed.startsWith("["))) {
            return Optional.empty();
        }
        try {
            return Optional.of(mapper.readValue(trimmed, Object.class));
        } catch (JsonProcessingException e) {
            return Optional.empty();
        }
    }

    public WorkflowDefinition readDefinition(String json) {
        try {
            return mapper.readValue(json, WorkflowDefinition.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Stored workflow definition is corrupt", e);
        }
    }

    public WorkflowDefinition readDefinitionStrict(String json) {
        try {
            return strict.readValue(json, WorkflowDefinition.class);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(cleanMessage(e), e);
        }
    }

    public JsonNode readTree(String json) {
        try {
            return mapper.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Request body is not valid JSON", e);
        }
    }

    public String writeTree(JsonNode node) {
        try {
            return mapper.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unable to serialise JSON node", e);
        }
    }

    public Object readAny(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return mapper.readValue(json, Object.class);
        } catch (JsonProcessingException e) {
            return json;
        }
    }

    private String cleanMessage(JsonProcessingException e) {
        String message = e.getOriginalMessage();
        if (message == null) {
            return "Invalid workflow JSON";
        }
        int newline = message.indexOf('\n');
        return newline > 0 ? message.substring(0, newline) : message;
    }

    public List<Object> convertList(Object value) {
        return mapper.convertValue(value, new TypeReference<>() {
        });
    }

    public <T> List<T> convertList(Object value, Class<T> elementType) {
        if (value == null) {
            return List.of();
        }
        try {
            return mapper.convertValue(value,
                    mapper.getTypeFactory().constructCollectionType(List.class, elementType));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Unable to convert value to List<" + elementType.getSimpleName()
                    + ">: " + rootMessage(e), e);
        }
    }

    private static String rootMessage(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        String message = current.getMessage();
        return message == null || message.isBlank() ? current.getClass().getSimpleName() : message;
    }
}
