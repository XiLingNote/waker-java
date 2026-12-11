package com.waker.common.json;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.util.Map;

/**
 * Shared thread-safe Jackson utilities configured with ISO-8601 Instant serialization.
 */
public final class JsonUtils {

    private static final ObjectMapper OBJECT_MAPPER = createObjectMapper();

    private JsonUtils() {}

    public static ObjectMapper createObjectMapper() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        mapper.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        return mapper;
    }

    public static ObjectMapper mapper() {
        return OBJECT_MAPPER;
    }

    public static String toJson(Object value) {
        try {
            return OBJECT_MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new WakerException(ErrorCode.SERIALIZATION_ERROR, "Failed to serialize object to JSON", ex);
        }
    }

    public static <T> T fromJson(String json, Class<T> targetType) {
        try {
            return OBJECT_MAPPER.readValue(json, targetType);
        } catch (JsonProcessingException ex) {
            throw new WakerException(
                    ErrorCode.SERIALIZATION_ERROR, "Failed to deserialize JSON to " + targetType.getSimpleName(), ex);
        }
    }

    public static <T> T fromJson(String json, TypeReference<T> typeReference) {
        try {
            return OBJECT_MAPPER.readValue(json, typeReference);
        } catch (JsonProcessingException ex) {
            throw new WakerException(ErrorCode.SERIALIZATION_ERROR, "Failed to deserialize JSON", ex);
        }
    }

    public static JsonNode readTree(String json) {
        try {
            return OBJECT_MAPPER.readTree(json);
        } catch (JsonProcessingException ex) {
            throw new WakerException(ErrorCode.SERIALIZATION_ERROR, "Failed to parse JSON tree", ex);
        }
    }

    public static Map<String, Object> toMap(Object value) {
        if (value == null) {
            return Map.of();
        }
        return OBJECT_MAPPER.convertValue(value, new TypeReference<>() {});
    }
}
